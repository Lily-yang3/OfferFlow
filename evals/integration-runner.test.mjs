import assert from 'node:assert/strict'
import { describe, it } from 'node:test'
import { mkdir, mkdtemp, readFile, rm, writeFile } from 'node:fs/promises'
import { join, relative } from 'node:path'
import { fileURLToPath } from 'node:url'
import { bindInvocations, NON_AUTH_RECIPES } from './non-auth-recipes.mjs'
import { LOCAL_IMAGES, LocalResources, isolatedPort, ownedContainer, redactedEnvironment, validateInfrastructure } from './local-resources.mjs'
import { evaluateCases, loadRun, runFiles } from './runner.mjs'

describe('fixed invocation and capability admission (synthetic runner evidence only)', () => {
  const recipe = NON_AUTH_RECIPES.find((entry) => entry.id === 'plans-http-integration')
  const test = recipe.tests[1]
  const observed = test.invocations.map((entry) => ({ classname: test.class_name, name: entry.raw_name, status: 'passed' }))
  const method = test.methods[0]
  const registry = [{ id: 'SELF-ALL-PARAMETERS', minimum_level: 'integration' }]
  const mapping = [{ case_id: registry[0].id, evidence_level: 'integration',
    selectors: [{ classname: test.class_name, name: method, test_file: test.test_file }] }]
  const evaluate = (tests) => evaluateCases(registry, mapping, {
    evidence: recipe.evidence, execution: { outcome: 'succeeded' }, report: { tests },
  })[0]

  it('binds every exact parameter instance and cannot hide a failing or skipped invocation', () => {
    const bound = bindInvocations(test, observed)
    assert.deepEqual(bound.filter((entry) => entry.name === method).map((entry) => entry.arguments), [{ value: false }, { value: true }])
    assert.equal(evaluate(bound).status, 'passed')
    assert.equal(evaluate(bound).evidence.length, 2)
    for (const [status, expected] of [['failed', 'failed'], ['error', 'failed'], ['skipped', 'skipped']]) {
      const changed = structuredClone(bound)
      changed[1].status = status
      assert.equal(evaluate(changed).status, expected)
    }
  })

  it('rejects missing, duplicate, extra and method-only substitutions before cases are evaluated', () => {
    for (const altered of [
      observed.slice(1), [...observed, observed[0]], [...observed.slice(1), observed[1]],
      observed.map((entry) => ({ ...entry, name: method })),
      observed.map((entry, index) => index ? entry : { ...entry, name: `${method}(boolean)[3]` }),
    ]) assert.throws(() => bindInvocations(test, altered), /selectors are missing or unexpected/)
  })

  it('requires all eight actual repetitions rather than treating one race as the repeated recipe', () => {
    const repeated = NON_AUTH_RECIPES.find((entry) => entry.id === 'calendar-http-integration').tests[0]
    const source = repeated.invocations.map((entry) => ({ name: entry.raw_name, status: 'passed' }))
    const result = bindInvocations(repeated, source)
    const invocations = result.filter((entry) => entry.arguments?.repetition)
    assert.deepEqual(invocations.map((entry) => entry.arguments.repetition), [1, 2, 3, 4, 5, 6, 7, 8])
    assert.throws(() => bindInvocations(repeated, source.filter((entry) => !entry.name.endsWith('[8]'))), /selectors/)
  })

  it('allows only the two explicitly reviewed unit contracts within real integration, never a generic level promotion', () => {
    const capability = NON_AUTH_RECIPES.find((entry) => entry.id === 'agent-contract-integration').evidence
    for (const [id, level, outcome] of [
      ['BUD-007', 'unit', 'passed'], ['BUD-008', 'unit', 'passed'],
      ['SELF-OTHER-UNIT', 'unit', 'not_run'], ['BUD-007', 'browser', 'not_run'],
    ]) {
      const value = evaluateCases([{ id, minimum_level: level }], [{ ...mapping[0], case_id: id }], {
        evidence: capability, execution: { outcome: 'succeeded' }, report: { tests: bindInvocations(test, observed) },
      })[0]
      assert.equal(value.status, outcome)
    }
    const mocked = evaluateCases([{ id: 'BUD-007', minimum_level: 'unit' }], [{ ...mapping[0], case_id: 'BUD-007' }], {
      evidence: { ...capability, database: 'mocked' }, execution: { outcome: 'succeeded' }, report: { tests: bindInvocations(test, observed) },
    })
    assert.equal(mocked[0].status, 'not_run')
  })
})

describe('local substrate ownership gates (no containers launched)', () => {
  const run = '01234567-89ab-4cde-8fed-0123456789ab'
  const nonce = '0123456789ab'
  const receipt = {
    id: 'a'.repeat(64), image: LOCAL_IMAGES.rabbit,
    labels: { 'dev.offerflow.workspace': nonce, 'dev.offerflow.eval.run': run, 'dev.offerflow.eval.service': 'rabbit' },
    ports: { '5672/tcp': [{ HostIp: '127.0.0.1', HostPort: '45999' }] },
    host: { PortBindings: { '5672/tcp': [{ HostIp: '127.0.0.1', HostPort: '45999' }] } },
  }
  it('requires the full ID, exact nonce, expected service and immutable image before destructive control', () => {
    assert.deepEqual(ownedContainer(receipt, run, nonce, 'rabbit'), receipt)
    for (const altered of [
      { ...receipt, id: 'preview-name' }, { ...receipt, image: LOCAL_IMAGES.mysql },
      { ...receipt, labels: { ...receipt.labels, 'dev.offerflow.eval.run': 'older-run' } },
      { ...receipt, labels: { ...receipt.labels, 'dev.offerflow.workspace': 'shared' } },
      { ...receipt, labels: { ...receipt.labels, 'dev.offerflow.eval.service': 'storage' } },
    ]) assert.throws(() => ownedContainer(altered, run, nonce, 'rabbit'))
    assert.throws(() => ownedContainer(receipt, run, nonce, 'mysql'))
  })

  it('can reconcile an interrupted real inspector using its unique workspace and pinned image, not its name', () => {
    const inspector = { id: 'b'.repeat(64), image: LOCAL_IMAGES.inspector,
      labels: { 'dev.offerflow.workspace': nonce, 'dev.offerflow.inspector': 'nonce-generated-name' } }
    assert.deepEqual(ownedContainer(inspector, run, nonce), inspector)
    assert.throws(() => ownedContainer({ ...inspector, image: LOCAL_IMAGES.storage }, run, nonce))
    assert.throws(() => ownedContainer({ ...inspector, labels: { ...inspector.labels, 'dev.offerflow.workspace': 'shared' } }, run, nonce))
  })

  it('rejects shared ports, wildcard listeners, duplicate bindings and configurable command fields', () => {
    assert.equal(isolatedPort(receipt, 5672), 45999)
    for (const bindings of [
      [{ HostIp: '127.0.0.1', HostPort: '56777' }], [{ HostIp: '0.0.0.0', HostPort: '45999' }],
      [{ HostIp: '127.0.0.1', HostPort: '8101' }], [],
      [...receipt.ports['5672/tcp'], ...receipt.ports['5672/tcp']],
    ]) assert.throws(() => isolatedPort({ ...receipt, ports: { '5672/tcp': bindings } }, 5672))
    const config = { docker: '/installed/bin/docker', docker_config: '/installed/context', docker_context: 'local-only' }
    validateInfrastructure(config)
    for (const altered of [{ ...config, command: 'arbitrary' }, { ...config, docker_context: '--remote' },
      { ...config, docker: './unreviewed' }]) assert.throws(() => validateInfrastructure(altered))
  })

  it('retains reproducible ephemeral credential hashes, not plaintext credentials in command evidence', () => {
    const result = redactedEnvironment({ OFFERFLOW_DB_PASSWORD: 'synthetic-only', OFFERFLOW_ASSETS_SECRET_KEY: 'synthetic-only', PATH: '/installed' })
    assert.equal(result.PATH, '/installed')
    assert.match(result.OFFERFLOW_DB_PASSWORD.ephemeral_value_sha256, /^[a-f0-9]{64}$/)
    assert.equal(JSON.stringify(result).includes('synthetic-only'), false)
  })

  it('rejects dynamically reassigned ports even when the current endpoint is loopback-only', () => {
    for (const hostPort of ['', '0', '46000']) {
      const changed = { ...receipt, host: { PortBindings: { '5672/tcp': [{ HostIp: '127.0.0.1', HostPort: hostPort }] } } }
      assert.throws(() => isolatedPort(changed, 5672), /explicitly fixed/)
    }
    assert.throws(() => isolatedPort({ ...receipt, host: undefined }, 5672), /explicitly fixed/)
  })

  it('retains resources if the Docker endpoint or daemon changes before cleanup', async () => {
    const root = fileURLToPath(new URL('../', import.meta.url))
    for (const mutation of ['local-endpoint', 'daemon', 'remote-endpoint']) {
      const directory = await mkdtemp(join(root, '.cache/eval-runtime-identity-self-test-'))
      try {
        const executable = join(directory, 'docker')
        await writeFile(executable, 'Synthetic identity only; never executed.\n')
        const resource = new LocalResources({
          output: directory, config: { infrastructure: {
            docker: executable, docker_config: directory, docker_context: 'synthetic-only',
          } },
          toolchain: { env: {}, javaHome: directory }, runId: run, sourceDigest: 'f'.repeat(64),
          recipe: { resources: { mysql: true, rabbit: false, storage: false } },
        })
        let endpoint = 'unix:///synthetic-original.sock'
        let daemon = 'synthetic-original-daemon'
        const commands = []
        resource.command = async (args) => {
          commands.push(args)
          if (args[0] === 'context') return { stdout: JSON.stringify([{
            Name: 'synthetic-only', Endpoints: { docker: { Host: endpoint } },
          }]) }
          if (args[0] === 'info') return { stdout: JSON.stringify(daemon) }
          if (args[0] === 'image') return { stdout: JSON.stringify({
            id: LOCAL_IMAGES.mysql, os: 'linux', architecture: 'arm64', layers: ['synthetic-only'],
          }) }
          if (args[0] === 'ps' || (['volume', 'network'].includes(args[0]) && args[1] === 'ls')) return { stdout: '' }
          throw new Error(`Unexpected synthetic Docker operation: ${args.join(' ')}`)
        }
        resource.images = await resource.imageInputs()
        commands.length = 0
        if (mutation === 'daemon') daemon = 'synthetic-replacement-daemon'
        else endpoint = mutation === 'local-endpoint' ? 'unix:///synthetic-other.sock' : 'tcp://synthetic.invalid:2375'
        const cleanup = await resource.finish({ outcome: 'succeeded' })
        assert.equal(cleanup.outcome, 'cleanup_unconfirmed_resources_retained', mutation)
        assert.equal(cleanup.errors.length, 1)
        assert.equal(commands.some((args) => ['ps', 'logs', 'rm', 'volume', 'network'].includes(args[0])), false)
        if (mutation === 'remote-endpoint') assert.equal(commands.some((args) => ['info', 'image'].includes(args[0])), false)
      } finally { await rm(directory, { recursive: true, force: true }) }
    }
  })

  it('cannot redirect cleanup by changing an alias after the last image check', async () => {
    const root = fileURLToPath(new URL('../', import.meta.url))
    const directory = await mkdtemp(join(root, '.cache/eval-runtime-race-self-test-'))
    try {
      await mkdir(join(directory, 'resources'))
      const stateFile = join(directory, 'state.json')
      const originalEndpoint = 'unix:///synthetic-original.sock'
      const container = { ...receipt, id: 'c'.repeat(64), image: LOCAL_IMAGES.mysql, state: { Running: true },
        labels: { ...receipt.labels, 'dev.offerflow.eval.service': 'mysql' } }
      await writeFile(stateFile, JSON.stringify({
        alias: originalEndpoint, original: originalEndpoint, present: true, arm: false, calls: [], container,
      }))
      const program = join(directory, 'docker-fixture.cjs')
      await writeFile(program, `
const fs = require('node:fs')
const state = JSON.parse(fs.readFileSync(process.env.SELF_STATE, 'utf8'))
const [flag, value, ...args] = process.argv.slice(2)
if (!['--context', '--host'].includes(flag)) throw new Error('Unexpected synthetic target')
const target = flag === '--host' ? value : state.alias
state.calls.push({ flag, target, args })
let output = ''
if (args[0] === 'context') output = JSON.stringify([{ Name: 'synthetic-only', Endpoints: { docker: { Host: state.alias } } }])
else if (args[0] === 'info') output = JSON.stringify(target === state.original ? 'original-daemon' : 'other-daemon')
else if (args[0] === 'image') {
  output = JSON.stringify({ id: state.container.image, os: 'linux', architecture: 'arm64', layers: ['synthetic'] })
  if (state.arm) state.alias = 'unix:///synthetic-other.sock'
} else if (args[0] === 'ps') output = target === state.original && state.present ? state.container.id : ''
else if (args[0] === 'inspect' && target === state.original && state.present) output = JSON.stringify(state.container)
else if (args[0] === 'rm' && target === state.original && args.includes(state.container.id)) state.present = false
else if (args[0] !== 'logs' && !(['volume', 'network'].includes(args[0]) && args[1] === 'ls')) throw new Error('Unexpected synthetic operation')
fs.writeFileSync(process.env.SELF_STATE, JSON.stringify(state))
process.stdout.write(output)
`)
      const executable = join(directory, 'docker')
      const quote = (text) => `'${text.replaceAll("'", "'\\''")}'`
      await writeFile(executable, `#!/bin/sh\nexec ${quote(process.execPath)} ${quote(program)} "$@"\n`, { mode: 0o700 })
      const resource = new LocalResources({
        output: directory, config: { infrastructure: {
          docker: executable, docker_config: directory, docker_context: 'synthetic-only',
        } },
        toolchain: { env: { SELF_STATE: stateFile }, javaHome: directory }, runId: run, sourceDigest: 'f'.repeat(64),
        recipe: { resources: { mysql: true, rabbit: false, storage: false } },
      })
      resource.images = await resource.imageInputs()
      resource.receipts = [container]
      const armed = JSON.parse(await readFile(stateFile, 'utf8'))
      await writeFile(stateFile, JSON.stringify({ ...armed, arm: true, calls: [] }))
      const cleanup = await resource.finish({ outcome: 'succeeded' })
      const after = JSON.parse(await readFile(stateFile, 'utf8'))
      assert.equal(cleanup.outcome, 'owned_resources_removed')
      assert.equal(after.present, false, 'The originally created container must actually be removed, not hidden by an empty query on another daemon')
      assert.deepEqual(cleanup.containers.map((entry) => entry.id), [container.id])
      const actions = after.calls.filter((call) => ['ps', 'inspect', 'logs', 'rm', 'volume', 'network'].includes(call.args[0]))
      assert(actions.length > 0 && actions.every((call) => call.flag === '--host' && call.target === originalEndpoint))
    } finally { await rm(directory, { recursive: true, force: true }) }
  })
})

describe('resource lifetime surrounds setup and execution (synthetic failures, no containers or application tests)', () => {
  for (const failSetup of [true, false]) it(`cleans after ${failSetup ? 'setup fails' : 'the test process exits nonzero'}, not before execution`, async () => {
    const root = fileURLToPath(new URL('../', import.meta.url))
    await mkdir(join(root, '.cache'), { recursive: true })
    const directory = await mkdtemp(join(root, '.cache/eval-resource-lifetime-self-test-'))
    const originalStart = LocalResources.prototype.start
    const originalFinish = LocalResources.prototype.finish
    const trace = []
    try {
      for (const folder of ['maven/bin', 'repository', 'java/bin']) await mkdir(join(directory, folder), { recursive: true })
      await writeFile(join(directory, 'java/bin/java'), '#!/bin/sh\necho \'openjdk version "25.0.4"\' >&2\n', { mode: 0o700 })
      await writeFile(join(directory, 'java/release'), 'PURPOSE=synthetic_runner_failure\n')
      await writeFile(join(directory, 'maven/bin/mvn'),
        '#!/bin/sh\nif [ "$1" = "--version" ]; then echo "Apache Maven 3.10.1"; exit 0; fi\necho "intentional runner fixture failure" >&2\nexit 9\n',
        { mode: 0o700 })
      await writeFile(join(directory, 'repository/synthetic.jar'), 'Not a dependency; no Java application is executed.\n')
      const config = join(directory, 'config.json')
      await writeFile(config, JSON.stringify({
        schema_version: 'offerflow-local-config/2', maven_home: relative(root, join(directory, 'maven')),
        maven_repository: relative(root, join(directory, 'repository')), java_home: join(directory, 'java'), timeout_ms: 5000,
        infrastructure: { docker: '/unused/self-test/docker', docker_config: '/unused/self-test/config', docker_context: 'self-test' },
      }))
      LocalResources.prototype.start = async function () {
        trace.push('start')
        if (failSetup) throw new Error('Synthetic resource setup failure before the test process')
        return this.env
      }
      LocalResources.prototype.finish = async function (execution) {
        trace.push('finish')
        if (failSetup) assert.equal(execution, undefined)
        else {
          assert.equal(execution.outcome, 'nonzero_exit')
          assert.equal(execution.exit_code, 9)
        }
        return { outcome: 'owned_resources_removed', errors: [] }
      }
      const definition = await loadRun({ configFile: config, recipeId: 'calendar-http-integration' })
      const outcome = await runFiles(definition, join(directory, 'run'))
      assert.deepEqual(trace, ['start', 'finish'])
      assert.equal(outcome.outcome, 'failed')
      assert.equal(outcome.counts.statuses.passed, 0)
      assert.equal(outcome.counts.reported_application_tests, 0)
      const result = JSON.parse(await readFile(join(directory, 'run/result.json'), 'utf8'))
      assert.equal(result.issues.some((issue) => issue.includes('source_changed') || issue.includes('reviewed source hash mismatch')), false)
      if (failSetup) assert.equal(result.execution, null)
    } finally {
      LocalResources.prototype.start = originalStart
      LocalResources.prototype.finish = originalFinish
      await rm(directory, { recursive: true, force: true })
    }
  })
})
