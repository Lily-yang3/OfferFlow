import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import { existsSync } from 'node:fs'
import { mkdir, mkdtemp, readFile, rm, symlink, utimes, writeFile } from 'node:fs/promises'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'
import { setTimeout as delay } from 'node:timers/promises'
import { describe, it } from 'node:test'
import { sha256 } from './contracts.mjs'
import { parseSurefire } from './junit.mjs'
import { captureProcess } from './process.mjs'
import { evaluateCases, loadRun, readExecutionReport, RECIPE, RECIPES, RUN_VERSION, runFiles, verifyRun, verifySourceFiles } from './runner.mjs'

const root = fileURLToPath(new URL('../', import.meta.url))
const calendar = RECIPE.tests[0]
const parsing = RECIPES.find((recipe) => recipe.id === 'parsing-budget-unit')
const withTemp = async (action) => {
  await mkdir(join(root, '.cache'), { recursive: true })
  const directory = await mkdtemp(join(root, '.cache/eval-runner-self-test-'))
  try { return await action(directory) } finally { await rm(directory, { recursive: true, force: true }) }
}
const escape = (value) => value.replaceAll('&', '&amp;').replaceAll('"', '&quot;').replaceAll('<', '&lt;').replaceAll('>', '&gt;')
const xml = ({ tests = [{ name: 'first', status: 'passed' }], nonce = 'self-test-nonce', output = '', className = calendar.class_name } = {}) => {
  const count = (status) => tests.filter((test) => test.status === status).length
  return `<?xml version="1.0" encoding="UTF-8"?>
<testsuite xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance" name="${className}"
 tests="${tests.length}" failures="${count('failed')}" errors="${count('error')}" skipped="${count('skipped')}">
 <properties><property name="offerflow.eval.runId" value="${escape(nonce)}"/></properties>
 ${tests.map(({ name, status }) => `<testcase classname="${className}" name="${escape(name)}">`
   + (status === 'passed' ? '' : `<${{ failed: 'failure', error: 'error', skipped: 'skipped' }[status]} message="synthetic self-test"/>`)
   + '</testcase>').join('\n')}
 ${output}
</testsuite>`
}
const parse = (source, nonce = 'self-test-nonce') => parseSurefire(source, { className: calendar.class_name, runId: nonce })
const recipeXml = (test) => xml({ className: test.class_name, tests: test.methods.map((name) => ({ name, status: 'passed' })) })
const writeReports = async (directory, recipe, edit = (source) => source) => {
  const target = join(directory, 'project/server/target/surefire-reports')
  await mkdir(target, { recursive: true })
  for (const test of recipe.tests) await writeFile(join(target, `TEST-${test.class_name}.xml`), edit(recipeXml(test), test))
  return target
}
const executionWindow = () => ({ started_at: new Date().toISOString(), finished_at: new Date(Date.now() + 1000).toISOString() })
const syntheticRegistry = [
  { id: 'SELF-ALL', minimum_level: 'unit' }, { id: 'SELF-GAP', minimum_level: 'integration' },
]
const syntheticMappings = [{
  case_id: 'SELF-ALL', test_file: 'self-test-only.java', evidence_level: 'unit',
  selectors: [{ classname: calendar.class_name, name: 'first' }, { classname: calendar.class_name, name: 'second' }],
}]
const evaluate = (report, options = {}) => evaluateCases(syntheticRegistry, syntheticMappings, {
  evidence: RECIPE.evidence, execution: { outcome: 'succeeded' }, report, ...options,
})
const capture = (directory, script, options = {}) => captureProcess({
  executable: process.execPath, args: ['-e', script], cwd: directory,
  env: { PATH: process.env.PATH, PURPOSE: 'runner_self_test' }, timeoutMs: 5000,
  stdout: join(directory, 'stdout'), stderr: join(directory, 'stderr'), ...options,
})

describe('strict Surefire adapter (synthetic reports, not application results)', () => {
  it('reads exact selectors and all four outcomes without interpreting source-like output', () => {
    const source = xml({
      tests: [{ name: 'first', status: 'passed' }, { name: 'second', status: 'failed' },
        { name: 'third', status: 'error' }, { name: 'fourth', status: 'skipped' }],
      output: '<system-out><![CDATA[<testcase name="pretendPass"/>; process.exit(0);]]></system-out>',
    })
    assert.deepEqual(parse(source).tests.map((test) => test.status), ['passed', 'failed', 'error', 'skipped'])
    assert.equal(parse(source).tests.length, 4)
    assert.equal(parse(xml({ tests: [{ name: 'x&"<y>', status: 'passed' }] })).tests[0].name, 'x&"<y>')
  })

  it('rejects stale execution identities, ambiguous selectors and dishonest summary counts', () => {
    assert.throws(() => parse(xml({ nonce: 'old-run' })), /stale execution nonce/)
    assert.throws(() => parse(xml().replace('name="offerflow.eval.runId"', 'name="irrelevant"')), /execution nonce/)
    assert.throws(() => parse(xml({ tests: [{ name: 'same', status: 'passed' }, { name: 'same', status: 'skipped' }] })), /duplicate selector/)
    assert.throws(() => parse(xml().replace('failures="0"', 'failures="1"')), /summary disagrees/)
    assert.throws(() => parse(xml().replace('tests="1"', 'tests="10"')), /summary disagrees/)
    assert.throws(() => parse(xml({ tests: [] })), /empty test suite/)
    assert.throws(() => parse(xml().replace('</testcase>', '<skipped/><failure/></testcase>')), /ambiguous outcome/)
    assert.throws(() => parse(xml().replace('<testcase ', '<testcase status="notrun" ')), /unsupported testcase status/)
  })

  it('rejects a flaky suite summary even when every final testcase claims passed', () => {
    assert.equal(parse(xml().replace('tests="1"', 'tests="1" flakes="0"')).tests[0].status, 'passed')
    for (const value of ['1', '-1', 'unknown']) {
      assert.throws(() => parse(xml().replace('tests="1"', `tests="1" flakes="${value}"`)), /Invalid Surefire XML/)
    }
  })

  it('fails closed on malformed XML, DTD/entity tricks and unexpected nested test content', () => {
    for (const source of [
      '<!DOCTYPE testsuite [<!ENTITY external SYSTEM "file:///no-read">]>' + xml(),
      xml().replace('</testcase>', '</wrong>'),
      xml().replace('</testsuite>', ''),
      xml().replace('name="first"', 'name="first" name="second"'),
      xml().replace('name="first"', 'name="&external;"'),
      xml().replace('name="first"', 'name="&#0;"'),
      xml().replace('</testcase>', '<unknown/></testcase>'),
      xml().replace('</testcase>', '<system-out><testcase/></system-out></testcase>'),
      xml().replace('</testsuite>', '<system-out><testcase/></system-out></testsuite>'),
      xml() + '<testsuite/>',
      xml().replace('</testsuite>', '<?instruction run="anything"?></testsuite>'),
    ]) assert.throws(() => parse(source), /Invalid Surefire XML/)
  })
})

describe('all-of case evidence (SELF-* IDs are never part of the 80 designs)', () => {
  it('requires both exact assertions and keeps missing mappings not_run', () => {
    const report = parse(xml({ tests: [{ name: 'first', status: 'passed' }, { name: 'second', status: 'passed' }] }))
    assert.deepEqual(evaluate(report).map((entry) => entry.status), ['passed', 'not_run'])
    assert.equal(evaluate(report)[0].evidence.length, 2)
    assert.equal(evaluate(report)[1].reason, 'no_application_mapping')
    assert.equal(evaluate(parse(xml()))[0].reason, 'missing_selector')
  })

  it('does not let one pass hide another failure, error or skip', () => {
    for (const [status, expected] of [['failed', 'failed'], ['error', 'failed'], ['skipped', 'skipped']]) {
      const report = parse(xml({ tests: [{ name: 'first', status: 'passed' }, { name: 'second', status }] }))
      assert.equal(evaluate(report)[0].status, expected)
      assert.equal(evaluate(report)[0].evidence[1].status, status)
    }
  })

  it('cannot promote a good-looking XML result over process or provenance failures', () => {
    const report = parse(xml({ tests: [{ name: 'first', status: 'passed' }, { name: 'second', status: 'passed' }] }))
    for (const outcome of ['nonzero_exit', 'signalled', 'interrupted', 'timeout', 'spawn_error', 'orphaned_children']) {
      assert.equal(evaluate(report, { execution: { outcome } })[0].status, 'error')
    }
    for (const issue of ['source_changed_during_run', 'report_invalid', 'runtime_inputs_changed_during_run']) {
      assert.equal(evaluate(report, { issues: [issue] })[0].status, 'error')
    }
    const extraFailure = parse(xml({ tests: [...report.tests, { name: 'unmapped-failure', status: 'failed' }] }))
    assert.equal(evaluate(extraFailure)[0].reason, 'recipe_contains_other_nonpassing_tests')
    assert.equal(evaluate(undefined)[0].reason, 'missing_report')
  })

  it('never uses an ordinal unit/integration/browser ranking or a mocked database as real integration', () => {
    const report = parse(xml({ tests: [{ name: 'first', status: 'passed' }, { name: 'second', status: 'passed' }] }))
    const registry = [{ id: 'SELF-ALL', minimum_level: 'integration' }]
    for (const evidence of [
      { level: 'unit', database: 'none' },
      { level: 'browser', database: 'none', http: 'mocked' },
      { level: 'integration', database: 'mocked' },
    ]) {
      const cases = evaluateCases(registry, [{ ...syntheticMappings[0], evidence_level: evidence.level }], {
        evidence, report, execution: { outcome: 'succeeded' },
      })
      assert.equal(cases[0].status, 'not_run')
      assert.equal(cases[0].reason, 'insufficient_evidence_kind')
    }
  })

  it('requires all exact cross-file assertions instead of crediting one passing class', async () => withTemp(async (directory) => {
    const required = parsing.tests.slice(0, 2).map((test) => ({
      test_file: test.test_file, classname: test.class_name, name: test.methods[0],
    }))
    const mapping = { case_id: 'SELF-CROSS-FILE', evidence_level: 'unit', selectors: required }
    for (const [status, expected] of [['passed', 'passed'], ['failed', 'failed'], ['error', 'failed'], ['skipped', 'skipped']]) {
      const output = join(directory, status)
      const execution = { ...executionWindow(), outcome: 'succeeded' }
      await writeReports(output, parsing, (source, test) => test.class_name !== required[1].classname ? source : xml({
        className: test.class_name, tests: test.methods.map((name, index) => ({ name, status: index === 0 ? status : 'passed' })),
      }))
      const report = await readExecutionReport(output, execution, 'self-test-nonce', parsing.id)
      const cases = evaluateCases([{ id: mapping.case_id, minimum_level: 'unit' }], [mapping], {
        evidence: parsing.evidence, execution, report,
      })
      assert.equal(cases[0].status, expected)
      assert.deepEqual(cases[0].evidence.map((entry) => entry.test_file), required.map((entry) => entry.test_file))
      assert.equal(report.suites.length, parsing.tests.length)
      assert.equal(report.tests.length, parsing.tests.reduce((sum, test) => sum + test.methods.length, 0))
    }
  }))
})

describe('owned subprocess lifecycle (reviewed synthetic child code only)', () => {
  it('captures original stdout, stderr and nonzero exit even when stdout says passed', async () => withTemp(async (directory) => {
    const execution = await capture(directory, "console.log('passed'); console.error('synthetic failure'); process.exitCode = 7")
    assert.equal(execution.outcome, 'nonzero_exit')
    assert.equal(execution.exit_code, 7)
    assert.equal(await readFile(join(directory, 'stdout'), 'utf8'), 'passed\n')
    assert.equal(await readFile(join(directory, 'stderr'), 'utf8'), 'synthetic failure\n')
    await assert.rejects(() => capture(directory, "console.log('overwritten')"), /EEXIST/)
    assert.equal(await readFile(join(directory, 'stdout'), 'utf8'), 'passed\n')
  }))

  it('distinguishes missing executable and genuine signal termination', async () => withTemp(async (directory) => {
    const missing = await capture(directory, '', { executable: join(directory, 'not-installed') })
    assert.equal(missing.outcome, 'spawn_error')
    assert.equal(missing.error.code, 'ENOENT')
    const second = join(directory, 'signal')
    await mkdir(second)
    const interrupted = await capture(second, "process.kill(process.pid, 'SIGTERM')")
    assert.equal(interrupted.outcome, 'signalled')
    assert.equal(interrupted.signal, 'SIGTERM')
    assert.equal(interrupted.exit_code, null)
  }))

  it('times out and escalates only its own uncooperative child', async () => withTemp(async (directory) => {
    const execution = await capture(directory,
      "process.on('SIGTERM', () => {}); console.log('self-test ready'); setInterval(() => {}, 1000)", { timeoutMs: 500 })
    assert.equal(execution.outcome, 'timeout')
    assert.equal(execution.signal, 'SIGKILL')
    assert.ok(execution.duration_ms >= 500 && execution.duration_ms < 5000)
    assert.throws(() => process.kill(execution.pid, 0), { code: 'ESRCH' })
  }))

  it('records cancellation before launch and while a process is running', async () => withTemp(async (directory) => {
    const controller = new AbortController()
    const pending = capture(directory, "console.log('ready'); setInterval(() => {}, 1000)", { signal: controller.signal })
    try {
      for (let attempt = 0; attempt < 100; attempt += 1) {
        if (existsSync(join(directory, 'stdout')) && (await readFile(join(directory, 'stdout'), 'utf8')).includes('ready')) break
        await delay(10)
      }
      assert.match(await readFile(join(directory, 'stdout'), 'utf8'), /ready/)
    } finally {
      controller.abort('self-test cancellation')
    }
    const execution = await pending
    assert.equal(execution.outcome, 'interrupted')
    assert.equal(execution.signal, 'SIGTERM')
    const second = join(directory, 'before-launch')
    await mkdir(second)
    const before = await capture(second, "throw new Error('must not execute')", { signal: controller.signal })
    assert.equal(before.outcome, 'interrupted')
    assert.equal(before.pid, null)
    assert.equal(await readFile(join(second, 'stderr'), 'utf8'), '')
  }))

  it('rejects a zero-exit parent that leaves a child writer behind', async () => withTemp(async (directory) => {
    const execution = await capture(directory, `
      const { spawn } = require('node:child_process');
      const child = spawn(process.execPath, ['-e', 'setInterval(() => {}, 1000)'], { stdio: 'ignore' });
      console.log(child.pid); child.unref();
    `)
    assert.equal(execution.outcome, 'orphaned_children')
    assert.equal(execution.exit_code, 0)
    const pid = Number((await readFile(join(directory, 'stdout'), 'utf8')).trim())
    assert.throws(() => process.kill(pid, 0), { code: 'ESRCH' })
  }))
})

describe('source/report provenance and immutable archives', () => {
  it('detects actual executed-source changes and deletion after a synthetic subprocess', async () => withTemp(async (directory) => {
    const file = 'source.txt'
    const bytes = 'reviewed synthetic source\n'
    await writeFile(join(directory, file), bytes)
    const expected = [{ file, bytes: Buffer.byteLength(bytes), sha256: sha256(bytes) }]
    await verifySourceFiles(directory, expected)
    const execution = await capture(directory, "require('node:fs').writeFileSync('source.txt', 'changed during execution')")
    assert.equal(execution.outcome, 'succeeded')
    await assert.rejects(() => verifySourceFiles(directory, expected), /source changed/)
    await rm(join(directory, file))
    await assert.rejects(() => verifySourceFiles(directory, expected), /ENOENT/)
  }))

  it('captures only a fresh report and rejects stale bytes, old timestamps and symlinks', async () => withTemp(async (directory) => {
    const target = join(directory, 'project/server/target/surefire-reports')
    await mkdir(target, { recursive: true })
    const path = join(target, `TEST-${calendar.class_name}.xml`)
    const execution = executionWindow()
    const original = recipeXml(calendar)
    await writeFile(path, original)
    assert.equal((await readExecutionReport(directory, execution, 'self-test-nonce')).tests.length, calendar.methods.length)
    assert.equal(await readFile(join(directory, `raw-reports/TEST-${calendar.class_name}.xml`), 'utf8'), original)
    await rm(join(directory, 'raw-reports'), { recursive: true })
    await assert.rejects(() => readExecutionReport(directory, execution, 'new-run-nonce'), /stale execution nonce/)
    await rm(join(directory, 'raw-reports'), { recursive: true })
    await utimes(path, new Date('2000-01-01T00:00:00Z'), new Date('2000-01-01T00:00:00Z'))
    await assert.rejects(() => readExecutionReport(directory, execution, 'self-test-nonce'), /timestamp is outside/)
    await rm(path)
    await writeFile(join(directory, 'old.xml'), original)
    await symlink(join(directory, 'old.xml'), path)
    await assert.rejects(() => readExecutionReport(directory, execution, 'self-test-nonce'), /symlinks/)
  }))

  it('rejects a missing, duplicated, stale or substituted report/selector in any recipe class', async () => withTemp(async (directory) => {
    const chosen = parsing.tests[1]
    for (const problem of ['missing-report', 'extra-report', 'stale-nonce', 'wrong-class', 'missing-selector', 'duplicate-selector']) {
      const output = join(directory, problem)
      const execution = executionWindow()
      const target = await writeReports(output, parsing)
      const path = join(target, `TEST-${chosen.class_name}.xml`)
      const original = await readFile(path, 'utf8')
      if (problem === 'missing-report') await rm(path)
      if (problem === 'extra-report') await writeFile(join(target, 'TEST-untrusted.xml'), original)
      if (problem === 'stale-nonce') await writeFile(path, original.replace('self-test-nonce', 'earlier-run'))
      if (problem === 'wrong-class') await writeFile(path, recipeXml(parsing.tests[0]))
      if (problem === 'missing-selector') await writeFile(path, xml({
        className: chosen.class_name, tests: [{ name: chosen.methods[0], status: 'passed' }],
      }))
      if (problem === 'duplicate-selector') await writeFile(path, xml({
        className: chosen.class_name, tests: [0, 1].map(() => ({ name: chosen.methods[0], status: 'passed' })),
      }))
      await assert.rejects(() => readExecutionReport(output, execution, 'self-test-nonce', parsing.id),
        /expected exactly|stale execution nonce|unexpected test suite|recipe selectors|duplicate selector/, problem)
      assert.equal(await readFile(join(output, 'raw-reports', `TEST-${parsing.tests[0].class_name}.xml`), 'utf8'),
        recipeXml(parsing.tests[0]))
    }
  }))

  it('rejects mapping attempts to select commands, change recipe capabilities or alias a test file', async () => withTemp(async (directory) => {
    const configFile = 'evals/local-config.example.json'
    assert.equal((await loadRun({ configFile })).recipe_id, RECIPE.id)
    assert.equal((await loadRun({ configFile, recipeId: parsing.id })).recipe_id, parsing.id)
    for (const recipeId of ['anything; echo fixture', 'constructor', '../external', 'browser']) {
      await assert.rejects(() => loadRun({ configFile, recipeId }), /unknown trusted local recipe/)
    }
    const original = JSON.parse(await readFile(join(root, parsing.mapping_file), 'utf8'))
    const edits = [
      (mapping) => { mapping.cases[0].evidence_level = 'integration' },
      (mapping) => { mapping.cases[0].evidence_level = 'browser' },
      (mapping) => { mapping.cases[0].selectors[0].test_file = parsing.tests[1].test_file },
      (mapping) => { mapping.cases[0].selectors[0].classname = 'unreviewed.Class' },
      (mapping) => { mapping.cases[0].selectors[0].name = 'all*' },
      (mapping) => { mapping.cases[0].selectors.push(mapping.cases[0].selectors[0]) },
      (mapping) => { mapping.recipe_id = RECIPE.id },
      (mapping) => { mapping.command = 'not-an-allowed-control' },
      (mapping) => { mapping.sources.pop() },
    ]
    for (const [index, edit] of edits.entries()) {
      const mapping = structuredClone(original)
      edit(mapping)
      const mappingFile = join(directory, `${index}.json`)
      await writeFile(mappingFile, JSON.stringify(mapping))
      await assert.rejects(() => loadRun({ configFile, recipeId: parsing.id, mappingFile }),
        /trusted recipe evidence kind|unknown or duplicate exact selector|unsupported mapping|expected fields|pin every reviewed recipe input/)
    }
    assert.throws(() => { parsing.evidence.level = 'integration' }, TypeError)
    assert.throws(() => { parsing.tests[0].methods.push('external') }, TypeError)
  }))

  it('detects report tampering, missing/extra artifacts, changed seals and incomplete runs', async () => withTemp(async (directory) => {
    const raw = xml()
    await writeFile(join(directory, 'raw.xml'), raw)
    const result = {
      schema_version: RUN_VERSION, purpose: 'runner_self_test', run_id: 'synthetic-archive',
      outcome: 'not_an_application_result',
      artifacts: [{ file: 'raw.xml', bytes: Buffer.byteLength(raw), sha256: sha256(raw) }],
    }
    const bytes = `${JSON.stringify(result)}\n`
    const seal = sha256(bytes)
    await writeFile(join(directory, 'result.json'), bytes)
    assert.equal((await verifyRun(directory, seal)).integrity, 'verified')
    await writeFile(join(directory, 'raw.xml'), raw.replace('tests="1"', 'tests="2"'))
    await assert.rejects(() => verifyRun(directory, seal), /tampered/)
    await writeFile(join(directory, 'raw.xml'), raw)
    await writeFile(join(directory, 'extra.txt'), 'unsealed')
    await assert.rejects(() => verifyRun(directory, seal), /added/)
    await rm(join(directory, 'extra.txt'))
    await rm(join(directory, 'raw.xml'))
    await assert.rejects(() => verifyRun(directory, seal), /missing/)
    await writeFile(join(directory, 'result.json'), '{}')
    await assert.rejects(() => verifyRun(directory, seal), /external seal/)
    await rm(join(directory, 'result.json'))
    await assert.rejects(() => verifyRun(directory, seal), /ENOENT/)
  }))

  it('rejects copied or edited load handles, existing run directories and output escapes before execution', async () => withTemp(async (directory) => {
    const loaded = await loadRun({ configFile: 'evals/local-config.example.json' })
    const output = join(directory, 'never-created')
    await assert.rejects(() => runFiles(structuredClone(loaded), output), /unchanged original loadRun result/)
    loaded.mapping.cases[0].selectors[0].name = 'aHandFilledPass'
    await assert.rejects(() => runFiles(loaded, output), /unchanged original loadRun result/)
    assert.equal(existsSync(output), false)
    const original = await loadRun({ configFile: 'evals/local-config.example.json' })
    await assert.rejects(() => runFiles(original, directory), /EEXIST/)
    await assert.rejects(() => runFiles(original, join(root, 'evals/not-an-output')), /under this worktree/)
    assert.equal(existsSync(join(directory, 'started.json')), false)
  }))

  it('rejects arbitrary command/config fields and fixture options instead of turning data into commands', async () => withTemp(async (directory) => {
    const config = JSON.parse(await readFile(join(root, 'evals/local-config.example.json'), 'utf8'))
    config.command = 'echo not-authorized'
    const path = join(directory, 'command.json')
    await writeFile(path, JSON.stringify(config))
    await assert.rejects(() => loadRun({ configFile: path }), /expected fields/)
    const result = spawnSync(process.execPath, ['evals/cli.mjs', 'run', '--config', path, '--out', join(directory, 'out'),
      '--fixtures', 'anything; echo untrusted'], { cwd: root, encoding: 'utf8', shell: false, timeout: 10000 })
    assert.ifError(result.error)
    assert.equal(result.status, 1)
    assert.equal(result.stdout, '')
    assert.match(result.stderr, /Invalid or repeated option/)
    assert.equal(existsSync(join(directory, 'out')), false)
  }))
})
