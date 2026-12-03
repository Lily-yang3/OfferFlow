import { spawnSync } from 'node:child_process'
import { randomUUID } from 'node:crypto'
import { readFileSync } from 'node:fs'
import { access, lstat, mkdir, readFile, readdir, realpath, writeFile } from 'node:fs/promises'
import { constants } from 'node:fs'
import { dirname, isAbsolute, join, relative, resolve, sep } from 'node:path'
import { fileURLToPath } from 'node:url'
import { isDeepStrictEqual } from 'node:util'
import { ContractError, loadFoundation, location, sha256, verifyLoadedSnapshot } from './contracts.mjs'
import { parseSurefire } from './junit.mjs'
import { captureProcess } from './process.mjs'
import { NON_AUTH_RECIPES, bindInvocations } from './non-auth-recipes.mjs'
import { LocalResources, redactedEnvironment, validateInfrastructure } from './local-resources.mjs'

export const RUN_VERSION = 'offerflow-local-run/1'
const UNIT_EVIDENCE = Object.freeze({ level: 'unit', database: 'none', http: 'none', browser: 'none' })
const BUILD_FILES = [
  'server/pom.xml', 'server/.mvn/settings.xml', 'server/.mvn/wrapper/maven-wrapper.properties',
  'server/src/main/java/dev/offerflow/common/AppException.java',
]
const trustedRecipe = (id, mappingFile, tests, sources) => Object.freeze({
  id, mapping_file: mappingFile, evidence: UNIT_EVIDENCE,
  tests: Object.freeze(tests.map((test) => Object.freeze({ ...test, methods: Object.freeze(test.methods) }))),
  source_files: Object.freeze([...BUILD_FILES, ...sources, ...tests.map((test) => test.test_file)]),
})
export const RECIPES = Object.freeze([
  trustedRecipe('calendar-rules-unit', 'evals/application-mappings.v1.json', [{
    test_file: 'server/src/test/java/dev/offerflow/calendar/CalendarRulesTest.java',
    class_name: 'dev.offerflow.calendar.CalendarRulesTest',
    methods: [
      'adjacentEventsAreAllowedButPartialAndContainingOverlapsAreNot',
      'crossDayEventsAreStoredAsInstantsWithoutMovingPureDateLabels',
      'nonexistentSpringForwardLocalTimeIsRejectedRatherThanShifted',
      'theTwoFallBackOccurrencesAreDistinctAndRequireValidOffsets',
      'offsetsAndIanaZonesMustAgreeAndBareOffsetsAreNotZoneSettings',
      'nonpositiveDurationAndUnrepresentablePrecisionAreRejected',
      'preparationNeedsCompleteExplicitCoverageAndMayBridgeAdjacentWindows',
      'endingExactlyAtTheDeadlineIsLegalButExceedingItIsNot',
    ],
  }], [
    'server/src/main/java/dev/offerflow/calendar/CalendarRules.java',
    'server/src/main/java/dev/offerflow/calendar/CalendarModels.java',
  ]),
  trustedRecipe('parsing-budget-unit', 'evals/parsing-mappings.v2.json', [
    {
      test_file: 'server/src/test/java/dev/offerflow/parsing/TranscriptAssemblerTest.java',
      class_name: 'dev.offerflow.parsing.TranscriptAssemblerTest',
      methods: [
        'offsetsSortOutOfOrderChunksAndOnlyRemoveExactOverlapDuplicates',
        'missingDuplicateOrOutOfRangeChunksCannotBecomePartialSuccess',
        'unknownSpeechIsExplicitlyEmptyRatherThanInventedAndBlankSuccessIsRejected',
      ],
    },
    {
      test_file: 'server/src/test/java/dev/offerflow/jobs/JobStateMachineTest.java',
      class_name: 'dev.offerflow.jobs.JobStateMachineTest',
      methods: ['backoffIsBoundedAndOnlyTransientFailuresCanConsumeAnotherAttempt', 'retrySchedulingAndAdmissionStopAtTheAttemptLimit'],
    },
    {
      test_file: 'server/src/test/java/dev/offerflow/parsing/ProviderAdapterTest.java',
      class_name: 'dev.offerflow.parsing.ProviderAdapterTest',
      methods: ['rateLimitAndTimeoutAreTypedFailuresWithoutAnInternalRetryOrSuccessFallback'],
    },
    {
      test_file: 'server/src/test/java/dev/offerflow/parsing/ParsingHandlerTest.java',
      class_name: 'dev.offerflow.parsing.ParsingHandlerTest',
      methods: [
        'resultIsAProposalBoundToTheDurableRunAndSettledInvocation',
        'rateLimitHasKnownZeroUsageWhileTimeoutRetainsUnknownUsage',
        'knownUsageFromAnInvalidBodyIsSettledButNoSuccessfulResultIsReturned',
        'unclassifiedExecutionFailureDoesNotInventAReceiptOrDemoSuccess',
        'workerInvokesProviderOnlyOnceForEachClaimedAttempt',
      ],
    },
    {
      test_file: 'server/src/test/java/dev/offerflow/parsing/UsageBudgetServiceTest.java',
      class_name: 'dev.offerflow.parsing.UsageBudgetServiceTest',
      methods: ['exactBudgetAdmissionIncludesHeldUnknownAmountsAndTheIndependentCallLimit', 'unknownPriceCurrencyOrQuoteCannotBeTreatedAsFree'],
    },
    {
      test_file: 'server/src/test/java/dev/offerflow/parsing/ParsingAdmissionTest.java',
      class_name: 'dev.offerflow.parsing.ParsingAdmissionTest',
      methods: [
        'overBudgetPreparationRejectsBeforeProviderAndCreatesNoUsage',
        'unknownPricingPreparationRejectsBeforeProviderAndCreatesNoUsage',
        'exactBudgetPreparationReservesBeforeInvokingProvider',
      ],
    },
  ], [
    'server/src/main/java/dev/offerflow/parsing/TranscriptAssembler.java',
    'server/src/main/java/dev/offerflow/parsing/ParsingModels.java',
    'server/src/main/java/dev/offerflow/parsing/ParsingFailure.java',
    'server/src/main/java/dev/offerflow/parsing/ParsingSettings.java',
    'server/src/main/java/dev/offerflow/parsing/ProviderAdapter.java',
    'server/src/main/java/dev/offerflow/parsing/DemoProvider.java',
    'server/src/main/java/dev/offerflow/parsing/ParsingHandler.java',
    'server/src/main/java/dev/offerflow/parsing/ParsingService.java',
    'server/src/main/java/dev/offerflow/parsing/ParsingMapper.java',
    'server/src/main/java/dev/offerflow/parsing/UsageBudgetRules.java',
    'server/src/main/java/dev/offerflow/parsing/UsageBudgetService.java',
    'server/src/main/java/dev/offerflow/parsing/UsageModels.java',
    'server/src/main/java/dev/offerflow/parsing/UsageMapper.java',
    'server/src/main/java/dev/offerflow/jobs/JobRules.java',
    'server/src/main/java/dev/offerflow/jobs/JobModels.java',
    'server/src/main/java/dev/offerflow/jobs/JobMapper.java',
    'server/src/main/java/dev/offerflow/jobs/JobService.java',
    'server/src/main/java/dev/offerflow/jobs/JobWorker.java',
    'server/src/main/java/dev/offerflow/jobs/JobLogContext.java',
    'server/src/main/java/dev/offerflow/jobs/OutboxDispatcher.java',
    'server/src/main/java/dev/offerflow/assets/AssetModels.java',
  ]),
  ...NON_AUTH_RECIPES,
])
export const RECIPE = RECIPES[0]
export const IMPLEMENTATION_FILES = Object.freeze([
  'evals/contracts.mjs', 'evals/prepare.mjs', 'evals/cli.mjs',
  'evals/runner.mjs', 'evals/junit.mjs', 'evals/process.mjs',
  'evals/non-auth-recipes.mjs', 'evals/local-resources.mjs', 'evals/JdbcReady.java', 'evals/integration-runner.test.mjs',
  'evals/foundation.test.mjs', 'evals/runner.test.mjs', 'evals/review-binding.test.mjs',
])
const SEMANTIC_FILES = ['evals/deterministic-cases.v1.jsonl', 'evals/protocol.md']
const ROOT = fileURLToPath(new URL('../', import.meta.url))
const implementationAtImport = new Map(IMPLEMENTATION_FILES.map((file) => [file, sha256(readFileSync(join(ROOT, file)))]))
const loadedRuns = new WeakMap()
const check = (condition, field, reason) => {
  if (!condition) throw new ContractError(location('<local-run>', 1, field), reason)
}
const object = (value, keys, field) => {
  check(value !== null && typeof value === 'object' && !Array.isArray(value), field, 'expected an object')
  check(isDeepStrictEqual(Object.keys(value).sort(), [...keys].sort()), field, `expected fields: ${keys.join(', ')}`)
}
const text = (value, field) => check(typeof value === 'string' && value.trim().length > 0, field, 'expected nonempty text')
const digest = (value, field) => check(typeof value === 'string' && /^[0-9a-f]{64}$/.test(value), field, 'expected SHA-256')
const localPath = (value, field) => {
  check(typeof value === 'string' && value.length > 0 && !isAbsolute(value)
    && !value.includes('\\') && value.split('/').every((part) => part && part !== '.' && part !== '..'), field, 'expected a relative, non-traversing path')
}
const inside = (root, path) => path !== root && path.startsWith(`${root}${sep}`)
const recipeFor = (id) => {
  const recipe = RECIPES.find((entry) => entry.id === id)
  check(recipe, 'recipe', 'unknown trusted local recipe')
  return recipe
}
const selectorKey = (selector) => `${selector.classname}#${selector.name}`

async function regularFile(path) {
  const stat = await lstat(path)
  check(stat.isFile() && !stat.isSymbolicLink() && stat.nlink === 1, path, 'expected an unlinked regular file, not a symlink or hard link')
  check(await realpath(path) === path, path, 'symlinked path components are not supported')
  return stat
}

async function fileBytes(root, file) {
  const path = resolve(root, file)
  check(inside(root, path), file, 'file must stay inside the worktree')
  await regularFile(path)
  return readFile(path)
}

async function walk(directory, prefix = '') {
  const stat = await lstat(directory)
  check(stat.isDirectory() && !stat.isSymbolicLink(), directory, 'expected a real directory')
  const paths = []
  for (const entry of (await readdir(directory, { withFileTypes: true })).sort((a, b) => a.name.localeCompare(b.name, 'en'))) {
    const file = prefix ? `${prefix}/${entry.name}` : entry.name
    check(!entry.isSymbolicLink(), file, 'symlinks are not evidence')
    if (entry.isDirectory()) paths.push(...await walk(join(directory, entry.name), file))
    else {
      check(entry.isFile(), file, 'unsupported filesystem entry')
      paths.push(file)
    }
  }
  return paths.sort()
}

async function snapshot(root, files) {
  const buffers = new Map()
  const identities = []
  for (const file of [...new Set(files)].sort()) {
    const bytes = await fileBytes(root, file)
    buffers.set(file, bytes)
    identities.push({ file, bytes: bytes.length, sha256: sha256(bytes) })
  }
  return { buffers, identities }
}

export async function verifySourceFiles(root, expected) {
  const observed = await snapshot(root, expected.map((entry) => entry.file))
  check(isDeepStrictEqual(observed.identities, [...expected].sort((a, b) => a.file < b.file ? -1 : a.file > b.file ? 1 : 0)),
    'sources', 'executed source changed or disappeared')
  return observed.identities
}

async function parseFile(root, file) {
  localPath(file, file)
  const bytes = await fileBytes(root, file)
  let value
  try { value = JSON.parse(new TextDecoder('utf-8', { fatal: true }).decode(bytes)) } catch (error) {
    if (!(error instanceof SyntaxError || error instanceof TypeError)) throw error
    throw new ContractError(location(file), 'expected UTF-8 JSON')
  }
  return { value, hash: sha256(bytes) }
}

function selectMapping(value, recipe) {
  if (value.schema_version !== 'offerflow-local-mappings/3') return value
  object(value, ['schema_version', 'review', 'sources', 'recipes'], 'mapping bundle')
  check(Array.isArray(value.recipes) && value.recipes.length > 0, 'mapping.recipes', 'expected a bounded reviewed recipe bundle')
  const ids = new Set()
  for (const entry of value.recipes) {
    object(entry, ['recipe_id', 'cases'], 'mapping.recipes[]')
    check(NON_AUTH_RECIPES.some((item) => item.id === entry.recipe_id) && !ids.has(entry.recipe_id),
      'mapping.recipes', 'unknown or duplicate bounded recipe')
    ids.add(entry.recipe_id)
  }
  const selected = value.recipes.find((item) => item.recipe_id === recipe.id)
  check(selected, 'mapping.recipes', 'selected recipe is absent from the source bundle')
  return { schema_version: 'offerflow-local-mappings/2', review: value.review, sources: value.sources, ...selected }
}

function validateMapping(mapping, registry, recipe, requiredSources) {
  object(mapping, ['schema_version', 'recipe_id', 'review', 'sources', 'cases'], 'mapping')
  const legacy = mapping.schema_version === 'offerflow-local-mappings/1'
  check((legacy ? recipe.id === RECIPE.id : mapping.schema_version === 'offerflow-local-mappings/2')
    && mapping.recipe_id === recipe.id, 'mapping', 'unsupported mapping version or recipe')
  object(mapping.review, ['id', 'file', 'source_revision'], 'mapping.review')
  text(mapping.review.id, 'mapping.review.id')
  localPath(mapping.review.file, 'mapping.review.file')
  check(mapping.review.file.startsWith('evals/records/'), 'mapping.review.file', 'review must be an evals record')
  check(/^[0-9a-f]{40}$/.test(mapping.review.source_revision), 'mapping.review.source_revision', 'expected a full reviewed Git revision')
  check(Array.isArray(mapping.sources), 'mapping.sources', 'expected source pins')
  for (const pin of mapping.sources) {
    object(pin, ['file', 'sha256'], 'mapping.sources[]')
    localPath(pin.file, 'mapping.sources[].file')
    digest(pin.sha256, 'mapping.sources[].sha256')
  }
  check(isDeepStrictEqual(mapping.sources.map((pin) => pin.file).sort(), [...requiredSources].sort()),
    'mapping.sources', 'pin every reviewed recipe input exactly once')
  check(Array.isArray(mapping.cases) && mapping.cases.length > 0, 'mapping.cases', 'expected reviewed application mappings')
  const ids = new Set()
  for (const item of mapping.cases) {
    object(item, ['case_id', ...(legacy ? ['test_file'] : []), 'evidence_level', 'selectors', 'assertion_review'], 'mapping.cases[]')
    check(registry.some((entry) => entry.id === item.case_id) && !ids.has(item.case_id), 'mapping.case_id', 'unknown or duplicate case ID')
    if (recipe.source_scope === 'server') {
      check(!item.case_id.startsWith('AUTH-') && item.case_id !== 'DEL-009'
        && registry.find((entry) => entry.id === item.case_id).minimum_level !== 'browser',
      'mapping.case_id', 'outside the bounded non-authentication, non-browser assignment')
    }
    ids.add(item.case_id)
    check(item.evidence_level === recipe.evidence.level, 'mapping.evidence_level', 'mapping cannot change the trusted recipe evidence kind')
    text(item.assertion_review, 'mapping.assertion_review')
    check(Array.isArray(item.selectors) && item.selectors.length > 0, 'mapping.selectors', 'expected all required selectors')
    const selectors = new Set()
    for (const selector of item.selectors) {
      object(selector, [...(legacy ? [] : ['test_file']), 'classname', 'name'], 'mapping.selectors[]')
      const test = recipe.tests.find((entry) => entry.class_name === selector.classname
        && entry.test_file === (legacy ? item.test_file : selector.test_file))
      const key = selectorKey(selector)
      check(test?.methods.includes(selector.name) && !selectors.has(key),
        'mapping.selectors', 'unknown or duplicate exact selector')
      selectors.add(key)
    }
  }
}

function validateConfig(config) {
  const integrated = config.schema_version === 'offerflow-local-config/2'
  object(config, ['schema_version', 'maven_home', 'maven_repository', 'java_home', 'timeout_ms', ...(integrated ? ['infrastructure'] : [])], 'config')
  check(integrated || config.schema_version === 'offerflow-local-config/1', 'config.schema_version', 'unsupported config version')
  if (integrated) validateInfrastructure(config.infrastructure)
  for (const key of ['maven_home', 'maven_repository']) {
    localPath(config[key], `config.${key}`)
    check(config[key].startsWith('.cache/'), `config.${key}`, 'use an independent cache inside this worktree')
  }
  check(typeof config.java_home === 'string' && isAbsolute(config.java_home), 'config.java_home', 'use an already-installed absolute JDK path')
  check(Number.isSafeInteger(config.timeout_ms) && config.timeout_ms >= 1000 && config.timeout_ms <= 600000,
    'config.timeout_ms', 'expected 1000 through 600000 milliseconds')
}

function gitState(root) {
  const git = (...args) => {
    const result = spawnSync('git', ['--no-pager', ...args], {
      cwd: root, encoding: 'utf8', shell: false, timeout: 10000, maxBuffer: 16 * 1024 * 1024,
      env: { ...process.env, GIT_OPTIONAL_LOCKS: '0' },
    })
    if (result.error || result.status !== 0) throw new Error(`Cannot record Git provenance: ${result.error?.message ?? result.stderr}`)
    return result.stdout
  }
  const head = git('rev-parse', 'HEAD').trim()
  const status = git('status', '--porcelain=v1', '--untracked-files=all', '--', 'evals', 'server')
  const diff = git('diff', '--no-ext-diff', '--binary', 'HEAD', '--', 'evals', 'server')
  return { head, status, diff, dirty_sha256: sha256(`${status}\0${diff}`) }
}

async function sourceNames(root, controls, recipe) {
  return [...IMPLEMENTATION_FILES, ...(recipe.source_scope === 'server' ? BUILD_FILES.slice(0, 3) : recipe.source_files), ...controls,
    ...(await walk(join(root, 'server/src'), 'server/src'))]
}

export async function loadRun({ configFile, mappingFile, recipeId = RECIPE.id }) {
  const recipe = recipeFor(recipeId)
  const root = await realpath(ROOT)
  const configPath = relative(root, resolve(root, configFile))
  localPath(configPath, 'configFile')
  const mappingPath = relative(root, resolve(root, mappingFile ?? recipe.mapping_file))
  localPath(mappingPath, 'mappingFile')
  const foundation = await loadFoundation()
  verifyLoadedSnapshot(foundation, structuredClone(foundation))
  const [configSource, mappingSource] = await Promise.all([parseFile(root, configPath), parseFile(root, mappingPath)])
  validateConfig(configSource.value)
  check(!recipe.resources?.mysql || configSource.value.schema_version === 'offerflow-local-config/2',
    'config', 'integration recipes require explicit installed local infrastructure configuration')
  const recipeSources = recipe.source_scope === 'server'
    ? [...BUILD_FILES.slice(0, 3), ...await walk(join(root, 'server/src'), 'server/src')].sort() : recipe.source_files
  const mapping = selectMapping(mappingSource.value, recipe)
  validateMapping(mapping, foundation.registry, recipe, recipeSources)
  const reviewPath = mapping.review.file
  const reviewSource = await parseFile(root, reviewPath)
  const controls = [configPath, mappingPath, reviewPath, 'evals/protocol.md',
    ...foundation.identities.map((identity) => relative(root, identity.file))]
  const files = await snapshot(root, await sourceNames(root, controls, recipe))
  for (const [file, hash] of [[configPath, configSource.hash], [mappingPath, mappingSource.hash], [reviewPath, reviewSource.hash],
    ...foundation.identities.map((identity) => [relative(root, identity.file), identity.sha256])]) {
    check(files.identities.find((entry) => entry.file === file)?.sha256 === hash, file, 'source changed while loading')
  }
  const value = {
    root, recipe_id: recipe.id, config_path: configPath, mapping_path: mappingPath, controls,
    config: configSource.value, mapping, review: reviewSource.value, recipe_sources: recipeSources,
    foundation, sources: files.identities, git: gitState(root),
  }
  loadedRuns.set(value, { snapshot: structuredClone(value), buffers: files.buffers })
  return value
}

function verifyReview(data, recipe) {
  const { review, mapping } = data
  check(review.id === mapping.review.id && review.method === 'direct_self_review'
    && review.decision === 'approved_for_local_validation', 'review', 'a matching direct review is required')
  check(Array.isArray(review.files), 'review.files', 'expected reviewed file hashes')
  const required = [...new Set([...IMPLEMENTATION_FILES, ...data.recipe_sources, ...SEMANTIC_FILES, data.mapping_path])].sort()
  check(isDeepStrictEqual(review.files.map((pin) => pin.file).sort(), required), 'review.files', 'review must pin implementation, tests, recipe sources, registry, protocol and mapping exactly once')
  for (const pin of [...mapping.sources, ...review.files]) {
    digest(pin.sha256, 'review.sha256')
    check(data.sources.find((entry) => entry.file === pin.file)?.sha256 === pin.sha256, pin.file, 'reviewed source hash mismatch; review the changed source before running')
  }
  for (const [file, hash] of implementationAtImport) {
    check(data.sources.find((entry) => entry.file === file)?.sha256 === hash, file, 'loaded implementation changed on disk; restart after review')
  }
}

export function evaluateCases(registry, mappings, { evidence, execution, report, issues = [] }) {
  return registry.map((entry) => {
    const mapping = mappings.find((item) => item.case_id === entry.id)
    const base = { case_id: entry.id, minimum_level: entry.minimum_level }
    if (!mapping) return { ...base, status: 'not_run', reason: 'no_application_mapping', evidence: [] }
    const observed = mapping.selectors.flatMap((selector) => {
      const invocations = report?.tests.filter((test) => test.classname === selector.classname && test.name === selector.name) ?? []
      return (invocations.length ? invocations : [{ status: 'missing' }]).map((test) => ({
        ...selector, test_file: selector.test_file ?? mapping.test_file, ...test,
      }))
    })
    const result = (status, reason) => ({ ...base, status, reason, evidence: observed })
    // Evidence kinds are capabilities, not an ordinal ladder.
    const explicitlyProvenUnit = entry.minimum_level === 'unit' && evidence.level === 'integration'
      && evidence.database === 'real' && evidence.unit_assertions?.includes(entry.id)
    if (mapping.evidence_level !== evidence.level || (evidence.level !== entry.minimum_level && !explicitlyProvenUnit)
      || (entry.minimum_level === 'integration' && evidence.database !== 'real')) {
      return result('not_run', 'insufficient_evidence_kind')
    }
    if (issues.length) return result('error', issues.join('; '))
    if (!report) return result('error', 'missing_report')
    if (observed.some((test) => test.status === 'missing')) return result('error', 'missing_selector')
    if (observed.some((test) => ['failed', 'error'].includes(test.status))) return result('failed', 'assertion_failed')
    if (execution?.outcome !== 'succeeded') return result('error', `execution_${execution?.outcome ?? 'not_started'}`)
    if (observed.some((test) => test.status === 'skipped')) return result('skipped', 'required_selector_skipped')
    if (report.tests.some((test) => test.status !== 'passed')) return result('error', 'recipe_contains_other_nonpassing_tests')
    return result('passed', 'all_required_assertions_passed')
  })
}

const write = async (directory, file, bytes) => {
  const path = join(directory, file)
  await mkdir(dirname(path), { recursive: true, mode: 0o700 })
  await writeFile(path, bytes, { flag: 'wx', mode: 0o600 })
}
const json = (directory, file, value) => write(directory, file, `${JSON.stringify(value, null, 2)}\n`)
const identitiesDigest = (identities) => sha256(JSON.stringify(identities))
const javaOption = (value) => {
  const quote = value.includes('"') ? "'" : '"'
  check(!value.includes(quote) && !/[\0\r\n]/.test(value), 'out', 'JDK option paths cannot contain line breaks or both quote types')
  return `${quote}${value}${quote}`
}

async function fingerprintTree(directory, filter = () => true) {
  const identities = []
  for (const file of (await walk(directory)).filter(filter)) {
    const path = join(directory, file)
    await regularFile(path)
    const bytes = await readFile(path)
    identities.push({ file, bytes: bytes.length, sha256: sha256(bytes) })
  }
  return identities
}

async function runtime(data, output) {
  const { root, config } = data
  const mavenHome = resolve(root, config.maven_home)
  const repository = resolve(root, config.maven_repository)
  for (const path of [mavenHome, repository]) {
    check(await realpath(path) === path && inside(join(root, '.cache'), path), path, 'runtime cache must not point outside this worktree')
    check(!inside(path, output) && !inside(output, path) && path !== output, path, 'runtime cache and run output must not overlap')
  }
  const javaHome = await realpath(config.java_home)
  const executable = join(mavenHome, 'bin/mvn')
  const java = join(javaHome, 'bin/java')
  await Promise.all([access(executable, constants.X_OK), access(java, constants.X_OK)])
  const tools = {
    maven: await fingerprintTree(mavenHome),
    repository: await fingerprintTree(repository, (file) => /\.(jar|pom)$/.test(file)),
    java: await snapshot(javaHome, ['bin/java', 'release']).then((value) => value.identities),
  }
  check(tools.repository.length > 0, 'config.maven_repository', 'offline dependency cache is empty')
  const home = join(output, 'home')
  const temporary = join(output, 'tmp')
  await Promise.all([mkdir(home, { mode: 0o700 }), mkdir(temporary, { mode: 0o700 })])
  const env = {
    PATH: `${join(javaHome, 'bin')}:/usr/bin:/bin`, JAVA_HOME: javaHome,
    HOME: home, MAVEN_USER_HOME: join(home, '.m2'), MAVEN_SKIP_RC: 'true',
    JDK_JAVA_OPTIONS: `${javaOption(`-Duser.home=${home}`)} -Duser.timezone=UTC -Duser.language=en -Duser.country=US`,
    TMPDIR: temporary, TMP: temporary, TEMP: temporary, LANG: 'C', LC_ALL: 'C', TZ: 'UTC',
  }
  return { mavenHome, repository, javaHome, executable, java, env, tools }
}

export async function readExecutionReport(output, execution, runId, recipeId = RECIPE.id) {
  const recipe = recipeFor(recipeId)
  const names = recipe.tests.map((test) => `TEST-${test.class_name}.xml`).sort()
  const directory = join(output, 'project/server/target/surefire-reports')
  const files = await walk(directory)
  const artifacts = []
  for (const file of files) {
    const path = join(directory, file)
    const stat = await regularFile(path)
    check(stat.mtimeMs >= Math.floor(Date.parse(execution.started_at) / 1000) * 1000
      && stat.mtimeMs <= Date.parse(execution.finished_at) + 1000, 'reports', 'report timestamp is outside this execution')
    const bytes = await readFile(path)
    await write(output, `raw-reports/${file}`, bytes)
    check(sha256(await readFile(path)) === sha256(bytes), 'reports', 'report changed while being captured')
    for (const prefix of ['project/server/target/surefire-reports', 'raw-reports']) {
      artifacts.push({ file: `${prefix}/${file}`, bytes: bytes.length, sha256: sha256(bytes) })
    }
  }
  check(isDeepStrictEqual(files.filter((file) => file.endsWith('.xml')), names), 'reports', 'expected exactly the trusted recipe reports')
  const suites = []
  for (const test of recipe.tests) {
    const bytes = await readFile(join(output, 'raw-reports', `TEST-${test.class_name}.xml`))
    const suite = parseSurefire(new TextDecoder('utf-8', { fatal: true }).decode(bytes), { className: test.class_name, runId })
    suites.push({ ...suite, tests: bindInvocations(test, suite.tests), test_file: test.test_file })
  }
  return {
    format: 'maven-surefire-xml', suites,
    tests: suites.flatMap((suite) => suite.tests.map((test) => ({ ...test, test_file: suite.test_file }))),
    artifacts,
  }
}

export async function runFiles(definition, requestedOutput, { signal } = {}) {
  const loaded = loadedRuns.get(definition)
  check(loaded && isDeepStrictEqual(definition, loaded.snapshot), 'run', 'requires the unchanged original loadRun result')
  const data = structuredClone(loaded.snapshot)
  const recipe = recipeFor(data.recipe_id)
  const buffers = loaded.buffers
  const output = resolve(data.root, requestedOutput)
  check(inside(join(data.root, '.cache'), output), 'out', 'run output must be under this worktree .cache/')
  check(await realpath(dirname(output)) === dirname(output), 'out', 'parent must exist without symlinks')
  await mkdir(output, { mode: 0o700 })
  const runId = randomUUID()
  const startedAt = new Date().toISOString()
  const issues = []
  let execution
  let report
  let toolchain
  let resources
  await json(output, 'started.json', {
    schema_version: RUN_VERSION, purpose: 'deterministic_application_execution', run_id: runId,
    started_at: startedAt, state: 'started_not_a_result', recipe,
    source_revision: data.git.head, dirty_sha256: data.git.dirty_sha256,
    review: data.mapping.review, config_file: data.config_path, mapping_file: data.mapping_path,
    source_binding: 'verified_load_snapshot', registry_designs: data.foundation.registry.length,
  })
  try {
    await json(output, 'source-manifest.json', data.sources)
    await write(output, 'git-status.txt', data.git.status)
    await write(output, 'git-diff.patch', data.git.diff)
    for (const [file, bytes] of buffers) {
      await write(output, `${file.startsWith('server/') ? 'project' : 'control'}/${file}`, bytes)
    }
    verifyReview(data, recipe)
    const current = await snapshot(data.root, await sourceNames(data.root, data.controls, recipe))
    check(isDeepStrictEqual(current.identities, data.sources) && isDeepStrictEqual(gitState(data.root), data.git),
      'sources', 'source changed between load and launch')
    let reportsPresent = false
    const originalReports = join(data.root, 'server/target/surefire-reports')
    try { await lstat(originalReports); reportsPresent = true } catch (error) {
      if (error.code !== 'ENOENT') throw error
    }
    const existing = reportsPresent ? await fingerprintTree(originalReports) : []
    await json(output, 'preexisting-reports.json', { directory: 'server/target/surefire-reports', eligible: false, files: existing })
    toolchain = await runtime(data, output)
    await json(output, 'runtime-inputs.json', toolchain.tools)
    toolchain.env.JDK_JAVA_OPTIONS += ` -Dofferflow.eval.runId=${runId}`
    if (recipe.resources?.mysql) {
      resources = new LocalResources({ output, config: data.config, toolchain, runId,
        sourceDigest: identitiesDigest(data.sources), recipe, signal })
      toolchain.env = await resources.start()
    }
    const cwd = join(output, 'project/server')
    const commands = {
      java_version: { executable: toolchain.java, args: ['-version'] },
      maven_version: { executable: toolchain.executable, args: ['--version'] },
      test: {
        executable: toolchain.executable,
        args: ['--offline', '--batch-mode', '--no-transfer-progress',
          '--settings', join(cwd, '.mvn/settings.xml'), '--global-settings', join(cwd, '.mvn/settings.xml'),
          `-Dmaven.repo.local=${toolchain.repository}`,
          `-Dtest=${recipe.tests.map((test) => `${test.class_name}#${test.methods.join('+')}`).join(',')}`,
          '-Dsurefire.failIfNoSpecifiedTests=true', '-DfailIfNoTests=true', '-Dmaven.test.failure.ignore=false',
          '-Dsurefire.rerunFailingTestsCount=0',
          '-DskipTests=false', '-Dmaven.test.skip=false', `-Dofferflow.eval.runId=${runId}`, '-Duser.timezone=UTC', 'test'],
      },
      cwd, environment: redactedEnvironment(toolchain.env),
    }
    await json(output, 'commands.json', commands)
    for (const [name, pattern] of [['java_version', /version "25(?:[."])/], ['maven_version', /Apache Maven 3\.10\.1(?:\s|$)/]]) {
      const probe = await captureProcess({
        ...commands[name], cwd, env: toolchain.env, timeoutMs: Math.min(10000, data.config.timeout_ms), signal,
        stdout: join(output, `${name}.stdout`), stderr: join(output, `${name}.stderr`),
      })
      await json(output, `${name}.json`, probe)
      const version = `${await readFile(join(output, `${name}.stdout`), 'utf8')}\n${await readFile(join(output, `${name}.stderr`), 'utf8')}`
      check(probe.outcome === 'succeeded' && pattern.test(version), name, 'required installed runtime version was not confirmed')
    }
    const target = join(cwd, 'target')
    try {
      await lstat(target)
      throw new Error('Preexisting execution target is ineligible')
    } catch (error) {
      if (error.code !== 'ENOENT') throw error
    }
    execution = await captureProcess({
      ...commands.test, cwd, env: toolchain.env, timeoutMs: data.config.timeout_ms, signal,
      stdout: join(output, 'test.stdout'), stderr: join(output, 'test.stderr'),
    })
    await json(output, 'execution.json', execution)
    try {
      report = await readExecutionReport(output, execution, runId, recipe.id)
      await json(output, 'parsed-report.json', report)
    } catch (error) {
      issues.push(`report_invalid: ${error.message}`)
      await json(output, 'report-error.json', { message: error.message })
    }
  } catch (error) {
    issues.push(`run_error: ${error.message}`)
    await json(output, 'run-error.json', { name: error.name, code: error.code ?? null, message: error.message })
  } finally {
    if (resources) {
      const cleanup = await resources.finish(execution)
      if (cleanup.outcome !== 'owned_resources_removed') issues.push(`resource_cleanup_unconfirmed: ${cleanup.errors.join('; ')}`)
    }
  }
  try {
    const after = await snapshot(data.root, await sourceNames(data.root, data.controls, recipe))
    const gitAfter = gitState(data.root)
    await json(output, 'source-after.json', { files: after.identities, git_head: gitAfter.head, dirty_sha256: gitAfter.dirty_sha256 })
    if (!isDeepStrictEqual(after.identities, data.sources) || !isDeepStrictEqual(gitAfter, data.git)) issues.push('source_changed_during_run')
    await verifySourceFiles(join(output, 'project'), data.sources.filter((entry) => entry.file.startsWith('server/')))
    if (toolchain) {
      const afterTools = {
        maven: await fingerprintTree(toolchain.mavenHome),
        repository: await fingerprintTree(toolchain.repository, (file) => /\.(jar|pom)$/.test(file)),
        java: await snapshot(toolchain.javaHome, ['bin/java', 'release']).then((value) => value.identities),
      }
      await json(output, 'runtime-after.json', afterTools)
      if (!isDeepStrictEqual(afterTools, toolchain.tools)) issues.push('runtime_inputs_changed_during_run')
    }
  } catch (error) {
    issues.push(`provenance_check_failed: ${error.message}`)
  }
  if (signal?.aborted && !issues.includes('interrupted')) issues.push('interrupted')
  const artifacts = await fingerprintTree(output)
  const boundArtifacts = [
    ...data.sources.map((entry) => ({ ...entry, file: `${entry.file.startsWith('server/') ? 'project' : 'control'}/${entry.file}` })),
    ...(report?.artifacts ?? []),
  ]
  for (const bound of boundArtifacts) {
    if (!isDeepStrictEqual(artifacts.find((entry) => entry.file === bound.file), bound)) {
      issues.push(`captured_artifact_changed: ${bound.file}`)
    }
  }
  const cases = evaluateCases(data.foundation.registry, data.mapping.cases, {
    evidence: recipe.evidence, execution, report, issues,
  })
  const statuses = Object.fromEntries(['passed', 'failed', 'error', 'skipped', 'not_run']
    .map((status) => [status, cases.filter((entry) => entry.status === status).length]))
  const mapped = new Set(data.mapping.cases.map((entry) => entry.case_id))
  const successful = !issues.length && execution?.outcome === 'succeeded'
    && cases.filter((entry) => mapped.has(entry.case_id)).every((entry) => entry.status === 'passed')
  const result = {
    schema_version: RUN_VERSION, purpose: 'deterministic_application_execution', run_id: runId,
    started_at: startedAt, finished_at: new Date().toISOString(),
    outcome: successful ? (statuses.not_run ? 'partial' : 'passed') : 'failed',
    source_revision: data.git.head, dirty_sha256: data.git.dirty_sha256,
    source_sha256: identitiesDigest(data.sources), config_file: data.config_path, mapping_file: data.mapping_path,
    review: data.mapping.review, recipe: recipe.id, evidence_kind: recipe.evidence,
    environment: { node: process.version, platform: process.platform, arch: process.arch },
    execution: execution ?? null, issues, cases,
    counts: {
      registry_designs: cases.length, mapped_designs: mapped.size, statuses,
      reported_application_tests: report?.tests.length ?? 0,
      reported_test_statuses: Object.fromEntries(['passed', 'failed', 'error', 'skipped']
        .map((status) => [status, report?.tests.filter((test) => test.status === status).length ?? 0])),
      runner_self_tests: 0, quality_scenes: 0, model_calls: recipe.evidence.level === 'unit' ? 0 : null,
      external_model_calls: 0,
    },
    artifacts,
    boundary: 'Only this fixed recipe and its mapped, reviewed assertions were attempted. Integration uses owned local substrates and explicitly synthetic provider output, never a real provider or quality claim. The design registry stays not_run. Separate runs are not one aggregate 56/80 execution.',
  }
  await json(output, 'result.json', result)
  const seal = sha256(await readFile(join(output, 'result.json')))
  await verifyRun(output, seal)
  return { directory: output, result_sha256: seal, outcome: result.outcome, counts: result.counts, exit_code: successful ? 0 : signal?.aborted ? 130 : 1 }
}

export async function verifyRun(directory, expectedSeal) {
  digest(expectedSeal, 'seal')
  const output = resolve(directory)
  await regularFile(join(output, 'result.json'))
  const bytes = await readFile(join(output, 'result.json'))
  check(sha256(bytes) === expectedSeal, 'result.json', 'result differs from the original external seal')
  const result = JSON.parse(bytes)
  check(result.schema_version === RUN_VERSION && Array.isArray(result.artifacts), 'result', 'unsupported result contract')
  const current = await fingerprintTree(output, (file) => file !== 'result.json')
  check(isDeepStrictEqual(current, result.artifacts), 'artifacts', 'missing, added or tampered run artifacts')
  return { purpose: 'archived_run_integrity_only', run_id: result.run_id, result_sha256: expectedSeal, integrity: 'verified', original_outcome: result.outcome }
}
