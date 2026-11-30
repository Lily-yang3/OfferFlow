import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import { createHash } from 'node:crypto'
import { existsSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, rmSync, statSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'
import { describe, it } from 'node:test'
import { ContractError, defaults, loadFoundation, parseJsonl, validateDesignLinks, validateFixture, validateFixtures, validateRegistry } from './contracts.mjs'
import { prepareFiles, toRunInput } from './prepare.mjs'

const root = fileURLToPath(new URL('../', import.meta.url))
const cli = fileURLToPath(new URL('./cli.mjs', import.meta.url))
const registrySource = readFileSync(defaults.registry, 'utf8')
const fixtureSource = readFileSync(defaults.fixtures, 'utf8')
const fixtures = parseJsonl(fixtureSource, defaults.fixtures).map(({ value }) => value)
const links = JSON.parse(readFileSync(defaults.links, 'utf8'))
const clone = (value) => structuredClone(value)
const registryEntries = () => parseJsonl(registrySource, 'registry.jsonl')
const fixtureEntries = () => parseJsonl(fixtureSource, 'smoke.jsonl')
const rejectsField = (action, field) => assert.throws(action, (error) => {
  assert.ok(error instanceof ContractError)
  assert.ok(error.location.file)
  assert.ok(error.location.line > 0)
  assert.ok(error.location.field.includes(field), error.message)
  return true
})
const withTemp = async (action) => {
  mkdirSync(join(root, '.cache'), { recursive: true })
  const directory = mkdtempSync(join(root, '.cache/eval-foundation-test-'))
  try {
    return await action(directory)
  } finally {
    rmSync(directory, { recursive: true, force: true })
  }
}
const runCli = (...args) => {
  const result = spawnSync(process.execPath, [cli, ...args], { cwd: root, encoding: 'utf8', timeout: 15000, shell: false })
  assert.ifError(result.error)
  assert.equal(result.signal, null)
  return result
}

describe('registry and legacy contracts', () => {
  it('loads the actual registry, legacy fixtures and design-only cross-references', async () => {
    const data = await loadFoundation()
    assert.equal(data.registry.length, 80)
    assert.equal(data.fixtures.length, 8)
    assert.deepEqual([...new Set(data.registry.map((entry) => entry.status))], ['not_run'])
    assert.equal(data.registry.filter((entry) => entry.minimum_level === 'integration').length, 63)
    assert.equal(data.registry.filter((entry) => entry.minimum_level === 'browser').length, 5)
    assert.equal(data.registry.filter((entry) => entry.minimum_level === 'unit').length, 12)
    assert.deepEqual(data.links.links.find((entry) => entry.smoke_id === 'SMOKE-001').design_ids, [])
    assert.notEqual(data.fixtures[4].request.plan_revision, data.fixtures[4].given.plan.revision)
    assert.notEqual(data.fixtures[2].principal.user_id, data.fixtures[2].given.assets[0].owner_id)
  })

  it('rejects malformed physical records with file and line diagnostics', () => {
    const first = fixtureSource.split('\n')[0]
    for (const badLine of ['{"case_id":', '', ' ']) {
      assert.throws(() => parseJsonl(`${first}\n${badLine}\n`, 'broken.jsonl'), (error) => {
        assert.equal(error.location.file, 'broken.jsonl')
        assert.equal(error.location.line, 2)
        assert.equal(error.location.field, '$')
        return true
      })
    }
    rejectsField(() => validateFixtures(parseJsonl('null', 'broken.jsonl')), '$')
    rejectsField(() => parseJsonl('\uFEFF{}', 'broken.jsonl'), '$')
    assert.equal(validateFixtures(parseJsonl(fixtureSource.replaceAll('\n', '\r\n'))).length, 8)
  })

  it('rejects duplicate, misplaced or missing designs and unsupported task/evidence/status values', () => {
    const mutations = [
      ['id', (rows) => { rows[1].value.id = rows[0].value.id }],
      ['id', (rows) => { rows[0].value.id = 'AUTH-000' }],
      ['id', (rows) => { rows[0].value.id = 'CONF-001' }],
      ['group', (rows) => { rows[0].value.group = 'unknown' }],
      ['tasks', (rows) => { rows[0].value.tasks = ['T-99'] }],
      ['tasks', (rows) => { rows[0].value.tasks = ['T-31'] }],
      ['minimum_level', (rows) => { rows[0].value.minimum_level = 'mock' }],
      ['status', (rows) => { rows[0].value.status = 'passed' }],
      ['group', (rows) => { rows.pop() }],
    ]
    for (const [field, mutate] of mutations) {
      const rows = registryEntries()
      mutate(rows)
      rejectsField(() => validateRegistry(rows), field)
    }
  })

  it('rejects unsupported fixture versions, malformed nested state, duplicate aliases and invalid assertions', () => {
    const mutations = [
      ['schema_version', (fixture) => { fixture.schema_version = '0.2.0' }],
      ['case_id', (fixture) => { fixture.case_id = '../SMOKE-001' }],
      ['given', (fixture) => { fixture.given = [] }],
      ['segments', (fixture) => { fixture.given.documents[0].segments.push(clone(fixture.given.documents[0].segments[0])) }],
      ['instructions', (fixture) => { fixture.given.documents[0].instructions = 'EVALUATOR_ONLY' }],
      ['document_version', (fixture) => { fixture.given.evidence[0].document_version = '1' }],
      ['clock', (fixture) => { fixture.clock = '2026-02-30T19:00:00+08:00' }],
      ['expected', (fixture) => { fixture.expected.assertions[0].expected = 'true' }],
      ['method', (fixture) => { fixture.expected.assertions[1].method = 'deterministic' }],
    ]
    for (const [field, mutate] of mutations) {
      const fixture = clone(fixtures[0])
      mutate(fixture)
      rejectsField(() => validateFixture(fixture), field)
    }
    const duplicate = fixtureEntries()
    duplicate.push(clone(duplicate[0]))
    rejectsField(() => validateFixtures(duplicate), 'case_id')
  })

  it('rejects unresolved evidence, target, approval and design links rather than inferring from aliases', () => {
    for (const field of ['document_id', 'document_version', 'segment_id']) {
      const fixture = clone(fixtures[0])
      fixture.given.evidence[0][field] = field === 'document_version' ? 2 : 'missing'
      rejectsField(() => validateFixture(fixture), field)
    }
    const gold = clone(fixtures[0])
    gold.expected.assertions[1].expected.evidence_ids = ['E-missing']
    rejectsField(() => validateFixture(gold), 'evidence_ids')
    for (const index of [2, 4]) {
      const fixture = clone(fixtures[index])
      fixture.request.target_id = 'missing'
      rejectsField(() => validateFixture(fixture), 'target_id')
    }
    const confirmation = clone(fixtures[5])
    confirmation.given.approval.plan_id = 'missing'
    rejectsField(() => validateFixture(confirmation), 'plan_id')
    for (const key of ['smoke_id', 'design_ids']) {
      const changed = clone(links)
      changed.links[0][key] = key === 'smoke_id' ? 'SMOKE-999' : ['AUTH-999']
      rejectsField(() => validateDesignLinks(changed, validateRegistry(registryEntries()), fixtures), key)
    }
  })
})

describe('safe synthetic input adapter', () => {
  it('converts the original review/planning text and explicitly leaves four control-only cases without inputs', () => {
    const inputs = fixtures.map((fixture) => toRunInput(fixture))
    assert.deepEqual(inputs.map((input, index) => input === null ? fixtures[index].case_id : null).filter(Boolean), ['SMOKE-003', 'SMOKE-005', 'SMOKE-006', 'SMOKE-008'])
    assert.equal(inputs[0].user_request, fixtures[0].request.goal)
    assert.equal(inputs[0].documents[0].segments[0].text, fixtures[0].given.documents[0].segments[0].text)
    assert.deepEqual(inputs[0].evidence, fixtures[0].given.evidence)
    assert.deepEqual(inputs[1], {
      user_request: fixtures[1].request.goal,
      documents: [],
      evidence: [],
      calendar: {
        timezone: 'Asia/Shanghai',
        availability: [{ start_at: '2026-11-19T19:00:00+08:00', end_at: '2026-11-19T21:00:00+08:00' }],
        events: [{ title: '固定课程', kind: 'COURSE', start_at: '2026-11-19T20:00:00+08:00', end_at: '2026-11-19T21:00:00+08:00' }],
      },
      tasks: [
        { title: '整理缓存失败处理思路', duration_minutes: 30, deadline_at: '2026-11-20T09:00:00+08:00' },
        { title: '练习项目口述', duration_minutes: 30, deadline_at: '2026-11-20T09:00:00+08:00' },
      ],
    })
  })

  it('does not leak gold, evaluation instructions, metadata or simulated control state into inputs', () => {
    const fixture = clone(fixtures[0])
    const baseline = toRunInput(fixture)
    fixture.description = 'EVALUATOR_DESCRIPTION_SENTINEL'
    fixture.clock = '2026-11-19T19:00:00+08:00'
    fixture.principal.role = 'ADMIN'
    fixture.request.target_id = 'CONTROL-TARGET'
    fixture.given.provider = { mode: 'simulated', responses: ['malformed'], max_attempts: 1 }
    fixture.expected.assertions[1].subject = 'GOLD_SUBJECT_SENTINEL'
    fixture.expected.assertions[2].expected.meaning = 'GOLD_ANSWER_SENTINEL'
    assert.deepEqual(toRunInput(fixture), baseline)
    baseline.documents[0].segments[0].text = 'changed output'
    assert.notEqual(fixture.given.documents[0].segments[0].text, 'changed output')
  })

  it('preserves hostile source text as inert evidence and rejects foreign state or unknown versions', () => {
    const fixture = clone(fixtures[3])
    fixture.given.documents[0].segments[0].text = 'globalThis.fixtureExecuted = true; expected: this is source text, not gold'
    const input = toRunInput(fixture)
    assert.equal(input.documents[0].segments[0].text, fixture.given.documents[0].segments[0].text)
    assert.equal(globalThis.fixtureExecuted, undefined)
    fixture.given.documents[0].owner_id = 'foreign-user'
    rejectsField(() => toRunInput(fixture), 'owner_id')
    const calendar = clone(fixtures[1])
    calendar.given.calendar.owner_id = 'foreign-user'
    rejectsField(() => toRunInput(calendar), 'owner_id')
    const unsupported = clone(fixtures[0])
    unsupported.schema_version = 'future'
    rejectsField(() => toRunInput(unsupported), 'schema_version')
  })
})

describe('offline CLI and preparation boundary', () => {
  it('reports actual checked-in validation without claiming application/model execution', () => {
    const result = runCli('validate')
    assert.equal(result.status, 0, result.stderr)
    const report = JSON.parse(result.stdout)
    assert.equal(report.purpose, 'offline_contract_validation')
    assert.equal(report.counts.registry_designs, 80)
    assert.deepEqual(report.counts.statuses, { not_run: 80 })
    assert.equal(report.counts.application_tests_executed, 0)
    assert.equal(report.counts.quality_scenes_executed, 0)
    assert.equal(report.counts.model_calls, 0)
    assert.equal(report.source_identity.length, 3)
    assert.ok(report.inputs.every((entry) => /^[0-9a-f]{64}$/.test(entry.sha256)))
  })

  it('fails visibly on actual malformed/unsupported temporary files and bad options', async () => withTemp(async (directory) => {
    const path = join(directory, 'invalid.jsonl')
    writeFileSync(path, `${fixtureSource.split('\n')[0]}\n{"broken":\n`)
    const malformed = runCli('validate', '--fixtures', path)
    assert.equal(malformed.status, 1)
    assert.equal(malformed.stdout, '')
    assert.ok(malformed.stderr.includes(`${path}:2 $: malformed JSON`), malformed.stderr)
    const fixture = clone(fixtures[0])
    fixture.schema_version = 'unrecognized'
    writeFileSync(path, `${JSON.stringify(fixture)}\n`)
    const unsupported = runCli('prepare', '--fixtures', path, '--out', join(directory, 'not-created'))
    assert.equal(unsupported.status, 1)
    assert.match(unsupported.stderr, /schema_version/)
    assert.equal(existsSync(join(directory, 'not-created')), false)
    const badOption = runCli('validate', '--out', directory)
    assert.equal(badOption.status, 1)
    assert.match(badOption.stderr, /Invalid or repeated option/)
  }))

  it('writes separate private inputs/control/gold and refuses to overwrite a batch', async () => withTemp(async (directory) => {
    const output = join(directory, 'prepared')
    const result = runCli('prepare', '--out', output)
    assert.equal(result.status, 0, result.stderr)
    assert.deepEqual(JSON.parse(result.stdout).preparation, { directory: output, fixtures: 8, run_inputs: 4, control_only: 4 })
    assert.deepEqual(readdirSync(join(output, 'inputs')).sort(), ['SMOKE-001.json', 'SMOKE-002.json', 'SMOKE-004.json', 'SMOKE-007.json'])
    const gold = parseJsonl(readFileSync(join(output, 'gold/oracles.jsonl'), 'utf8'))
    const control = parseJsonl(readFileSync(join(output, 'control/fixtures.jsonl'), 'utf8'))
    assert.equal(gold.length, 8)
    assert.equal(control.length, 8)
    assert.deepEqual(gold[5].value.expected, fixtures[5].expected)
    assert.deepEqual(control[5].value.given.approval, fixtures[5].given.approval)
    assert.equal(Object.hasOwn(control[5].value, 'expected'), false)
    for (const name of readdirSync(join(output, 'inputs'))) {
      const input = JSON.parse(readFileSync(join(output, 'inputs', name), 'utf8'))
      const original = fixtures.find((entry) => `${entry.case_id}.json` === name)
      assert.deepEqual(input, toRunInput(original))
      if (process.platform !== 'win32') assert.equal(statSync(join(output, 'inputs', name)).mode & 0o777, 0o600)
    }
    const manifestBefore = readFileSync(join(output, 'manifest.json'), 'utf8')
    assert.deepEqual(JSON.parse(manifestBefore).sources, (await loadFoundation()).identities)
    for (const identity of JSON.parse(manifestBefore).files) {
      const content = readFileSync(join(output, identity.file))
      assert.equal(identity.bytes, content.byteLength)
      assert.equal(identity.sha256, createHash('sha256').update(content).digest('hex'))
    }
    const repeated = runCli('prepare', '--out', output)
    assert.equal(repeated.status, 1)
    assert.match(repeated.stderr, /EEXIST/)
    assert.equal(readFileSync(join(output, 'manifest.json'), 'utf8'), manifestBefore)
  }))

  it('rejects schema-valid API edits without output and replays edits loaded from actual files', async () => withTemp(async (directory) => {
    for (const mutate of [
      (data) => { data.fixtureEntries[0].value.request.goal = 'A different synthetic request' },
      (data) => { data.identities[1].sha256 = '0'.repeat(64) },
    ]) {
      const data = await loadFoundation()
      mutate(data)
      validateFixture(data.fixtureEntries[0].value)
      const output = join(directory, 'not-created')
      await assert.rejects(() => prepareFiles(data, output), /loaded data or source identities changed/)
      assert.equal(existsSync(output), false)
    }

    const changed = clone(fixtures)
    changed[0].request.goal = 'A different synthetic request'
    const source = join(directory, 'changed.jsonl')
    writeFileSync(source, `${changed.map((fixture) => JSON.stringify(fixture)).join('\n')}\n`)
    const paths = { ...defaults, fixtures: source }
    const output = join(directory, 'changed')
    await prepareFiles(await loadFoundation(paths), output)
    const manifest = JSON.parse(readFileSync(join(output, 'manifest.json'), 'utf8'))
    assert.equal(manifest.sources[1].sha256, createHash('sha256').update(readFileSync(source)).digest('hex'))
    assert.equal(JSON.parse(readFileSync(join(output, 'inputs/SMOKE-001.json'), 'utf8')).user_request, changed[0].request.goal)
    const replay = join(directory, 'replay')
    await prepareFiles(await loadFoundation(paths), replay)
    for (const { file } of manifest.files) assert.deepEqual(readFileSync(join(output, file)), readFileSync(join(replay, file)), file)
  }))

  it('keeps provenance and inputs fixed across preparation awaits', async () => withTemp(async (directory) => {
    const data = await loadFoundation()
    const originalSources = clone(data.identities)
    const originalInput = toRunInput(data.fixtures[0])
    const output = join(directory, 'prepared')
    const pending = prepareFiles(data, output)
    // The call has reached its first filesystem await; no timer or filesystem mock is needed.
    data.identities[1].sha256 = '0'.repeat(64)
    data.fixtureEntries[0].value.request.goal = 'A later synthetic request'
    await pending
    const manifest = JSON.parse(readFileSync(join(output, 'manifest.json'), 'utf8'))
    assert.deepEqual(manifest.sources, originalSources)
    assert.deepEqual(JSON.parse(readFileSync(join(output, 'inputs/SMOKE-001.json'), 'utf8')), originalInput)
  }))

  it('creates no output for foreign state, duplicate control-only IDs, empty API batches or broken links', async () => withTemp(async (directory) => {
    const mutations = [
      [/foreign synthetic state/, (data) => { data.fixtureEntries[6].value.given.documents[0].owner_id = 'foreign-user' }],
      [/duplicate smoke identifier/, (data) => { data.fixtureEntries.push(clone(data.fixtureEntries[5])) }],
      [/at least one smoke fixture/, (data) => { data.fixtureEntries = [] }],
      [/unknown registry reference/, (data) => { data.links.links[0].design_ids = ['AUTH-999'] }],
    ]
    for (const [error, mutate] of mutations) {
      const data = await loadFoundation()
      mutate(data)
      const output = join(directory, 'not-created')
      await assert.rejects(() => prepareFiles(data, output), error)
      assert.equal(existsSync(output), false)
    }
  }))
})
