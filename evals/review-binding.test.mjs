import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import { existsSync } from 'node:fs'
import { cp, mkdir, mkdtemp, readFile, rm, writeFile } from 'node:fs/promises'
import { dirname, join } from 'node:path'
import { fileURLToPath } from 'node:url'
import { describe, it } from 'node:test'
import { sha256 } from './contracts.mjs'

const root = fileURLToPath(new URL('../', import.meta.url))
const registryFile = 'evals/deterministic-cases.v1.jsonl'
const protocolFile = 'evals/protocol.md'
const withCopy = async (action) => {
  await mkdir(join(root, '.cache'), { recursive: true })
  const directory = await mkdtemp(join(root, '.cache/eval-review-binding-test-'))
  try {
    // Copy only local sources; no build outputs, dependencies, private config or services.
    for (const file of ['evals', 'server/src', 'server/pom.xml', 'server/.mvn']) {
      await mkdir(dirname(join(directory, file)), { recursive: true })
      await cp(join(root, file), join(directory, file), { recursive: true, errorOnExist: true, force: false })
    }
    await mkdir(join(directory, '.cache'))
    return await action(directory)
  } finally {
    await rm(directory, { recursive: true, force: true })
  }
}
const cli = (directory, ...args) => {
  const result = spawnSync(process.execPath, ['evals/cli.mjs', ...args], {
    cwd: directory, encoding: 'utf8', shell: false, timeout: 15000,
  })
  assert.ifError(result.error)
  assert.equal(result.signal, null)
  return result
}
const changeSemantics = async (directory, file, caseId = 'CONF-005') => {
  const original = await readFile(join(directory, file), 'utf8')
  if (file === registryFile) {
    const records = original.trimEnd().split('\n').map((line) => JSON.parse(line))
    const design = records.find((entry) => entry.id === caseId)
    design.oracle = 'Synthetic changed oracle: also require a persisted rejection audit and unchanged calendar revision.'
    await writeFile(join(directory, file), `${records.map((entry) => JSON.stringify(entry)).join('\n')}\n`)
  } else {
    await writeFile(join(directory, file), `${original}\nSynthetic semantic change: all passing designs additionally require a persisted audit record.\n`)
  }
}

describe('reviewed semantic sources', () => {
  for (const recipe of [
    { mapping: 'evals/application-mappings.v1.json', case_id: 'CONF-005', options: [] },
    { mapping: 'evals/parsing-mappings.v2.json', case_id: 'BUD-001', options: ['--recipe', 'parsing-budget-unit'] },
  ]) for (const file of [registryFile, protocolFile]) {
    it(`rejects pre-load edits of ${file} for ${recipe.case_id} without changing the prior review`, async (context) => withCopy(async (directory) => {
      const mappingBytes = await readFile(join(directory, recipe.mapping))
      const mapping = JSON.parse(mappingBytes)
      const reviewPath = join(directory, mapping.review.file)
      const reviewBytes = await readFile(reviewPath)
      await changeSemantics(directory, file, recipe.case_id)
      const validation = cli(directory, 'validate')
      assert.equal(validation.status, 0, validation.stderr)
      assert.equal(JSON.parse(validation.stdout).counts.statuses.not_run, 80)
      // A fresh CLI loads changed on-disk bytes; no loadRun handle is ever edited.
      const execution = cli(directory, 'run', '--config', 'evals/local-config.example.json', '--out', '.cache/changed', ...recipe.options)
      assert.equal(execution.status, 1, execution.stderr)
      const result = JSON.parse(await readFile(join(directory, '.cache/changed/result.json'), 'utf8'))
      const failure = JSON.parse(await readFile(join(directory, '.cache/changed/run-error.json'), 'utf8'))
      assert.deepEqual(await readFile(reviewPath), reviewBytes)
      assert.deepEqual(await readFile(join(directory, recipe.mapping)), mappingBytes)
      context.diagnostic(JSON.stringify({
        purpose: 'synthetic_review_gate_regression', changed_before_load: file,
        unchanged_review_sha256: sha256(reviewBytes), recorded_error: failure.message,
        subprocess_started: result.execution !== null,
      }))
      assert.ok(failure.message.includes(`${file}: reviewed source hash mismatch`), failure.message)
      assert.equal(result.execution, null)
      assert.equal(result.counts.statuses.passed, 0)
      assert.equal(result.counts.reported_application_tests, 0)
      assert.equal(existsSync(join(directory, '.cache/changed/commands.json')), false)

      const missingPin = JSON.parse(reviewBytes)
      missingPin.files = missingPin.files.filter((entry) => entry.file !== file)
      await writeFile(reviewPath, JSON.stringify(missingPin))
      const omitted = cli(directory, 'run', '--config', 'evals/local-config.example.json', '--out', '.cache/omitted', ...recipe.options)
      assert.equal(omitted.status, 1, omitted.stderr)
      const missing = JSON.parse(await readFile(join(directory, '.cache/omitted/run-error.json'), 'utf8'))
      assert.match(missing.message, /review must pin .*registry, protocol/)
      assert.equal(existsSync(join(directory, '.cache/omitted/commands.json')), false)
    }))
  }

  it('verifies a previously sealed archive after live registry and protocol semantics change', async () => withCopy(async (directory) => {
    const archive = join(directory, '.cache/sealed-before-edit')
    await mkdir(archive)
    const artifacts = []
    for (const file of [registryFile, protocolFile]) {
      const bytes = await readFile(join(directory, file))
      const archivedFile = `control/${file}`
      await mkdir(dirname(join(archive, archivedFile)), { recursive: true })
      await writeFile(join(archive, archivedFile), bytes)
      artifacts.push({ file: archivedFile, bytes: bytes.length, sha256: sha256(bytes) })
    }
    const bytes = `${JSON.stringify({
      schema_version: 'offerflow-local-run/1', purpose: 'runner_self_test',
      run_id: 'sealed-before-semantic-edit', outcome: 'not_an_application_result', artifacts,
    })}\n`
    await writeFile(join(archive, 'result.json'), bytes)
    const seal = sha256(bytes)
    await changeSemantics(directory, registryFile)
    await changeSemantics(directory, protocolFile)
    const verified = cli(directory, 'verify-run', '--out', archive, '--seal', seal)
    assert.equal(verified.status, 0, verified.stderr)
    assert.deepEqual(JSON.parse(verified.stdout), {
      purpose: 'archived_run_integrity_only', run_id: 'sealed-before-semantic-edit',
      result_sha256: seal, integrity: 'verified', original_outcome: 'not_an_application_result',
    })
    assert.equal(sha256(await readFile(join(archive, 'result.json'))), seal)
  }))
})
