import { readFile } from 'node:fs/promises'
import { relative, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { CONTRACT_VERSION, defaults, groups, loadFoundation, sha256 } from './contracts.mjs'
import { prepareFiles } from './prepare.mjs'

const usage = [
  'Usage: node evals/cli.mjs validate|prepare [--registry FILE] [--fixtures FILE] [--links FILE] [--out NEW_DIRECTORY (prepare only)]',
  '       node evals/cli.mjs run --config FILE --out NEW_DIRECTORY [--recipe TRUSTED_RECIPE_ID] [--mapping FILE]',
  '       node evals/cli.mjs verify-run --out RUN_DIRECTORY --seal ORIGINAL_RESULT_SHA256',
  '       node evals/cli.mjs score --manifest FILE --runs FILE --gold FILE --out NEW_DIRECTORY [--images DIRECTORY (quality v2 only)]',
].join('\n')
const startedAt = new Date().toISOString()

try {
  const [command, ...args] = process.argv.slice(2)
  if (command === '--help' && args.length === 0) {
    console.log(usage)
  } else if (command === 'score') {
    const options = {}
    for (let index = 0; index < args.length; index += 2) {
      const flag = args[index], value = args[index + 1]
      if (!['--manifest', '--runs', '--gold', '--out', '--images'].includes(flag) || Object.hasOwn(options, flag) || !value || value.startsWith('--')) {
        throw new Error(`Invalid or repeated option. ${usage}`)
      }
      options[flag] = value
    }
    if (!['--manifest', '--runs', '--gold', '--out'].every(flag => options[flag])) throw new Error(usage)
    const { scoreQualityFiles } = await import('./quality.mjs')
    const result = await scoreQualityFiles({ manifestFile: options['--manifest'], runsFile: options['--runs'],
      goldFile: options['--gold'], output: resolve(options['--out']), imagesDirectory: options['--images'] })
    console.log(JSON.stringify(result, null, 2))
    process.exitCode = result.exit_code
  } else if (command === 'run' || command === 'verify-run') {
    const allowed = command === 'run' ? ['--config', '--out', '--recipe', '--mapping'] : ['--out', '--seal']
    const options = {}
    for (let index = 0; index < args.length; index += 2) {
      const flag = args[index]
      const value = args[index + 1]
      if (!allowed.includes(flag) || Object.hasOwn(options, flag) || !value || value.startsWith('--')) {
        throw new Error(`Invalid or repeated option. ${usage}`)
      }
      options[flag] = value
    }
    if (!options['--out'] || !(command === 'run' ? options['--config'] : options['--seal'])) throw new Error(usage)
    const { loadRun, runFiles, verifyRun } = await import('./runner.mjs')
    if (command === 'verify-run') {
      console.log(JSON.stringify(await verifyRun(resolve(options['--out']), options['--seal']), null, 2))
    } else {
      const controller = new AbortController()
      const interrupt = () => controller.abort('SIGINT')
      const terminate = () => controller.abort('SIGTERM')
      process.once('SIGINT', interrupt)
      process.once('SIGTERM', terminate)
      try {
        const loaded = await loadRun({ configFile: options['--config'], mappingFile: options['--mapping'], recipeId: options['--recipe'] })
        const result = await runFiles(loaded, options['--out'], { signal: controller.signal })
        console.log(JSON.stringify(result, null, 2))
        process.exitCode = result.exit_code
      } finally {
        process.removeListener('SIGINT', interrupt)
        process.removeListener('SIGTERM', terminate)
      }
    }
  } else {
    if (!['validate', 'prepare'].includes(command)) throw new Error(usage)
    const paths = { ...defaults }
    const seen = new Set()
    let output
    for (let index = 0; index < args.length; index += 2) {
      const flag = args[index]
      const value = args[index + 1]
      if (!['--registry', '--fixtures', '--links', ...(command === 'prepare' ? ['--out'] : [])].includes(flag) || seen.has(flag) || !value || value.startsWith('--')) {
        throw new Error(`Invalid or repeated option. ${usage}`)
      }
      seen.add(flag)
      if (flag === '--out') output = resolve(value)
      else paths[flag.slice(2)] = resolve(value)
    }
    if (command === 'prepare' && !output) throw new Error(`prepare requires --out. ${usage}`)
    const foundation = await loadFoundation(paths)
    const prepared = command === 'prepare' ? await prepareFiles(foundation, output) : undefined
    const sourceFiles = ['contracts.mjs', 'prepare.mjs', 'cli.mjs']
    const sourceIdentity = await Promise.all(sourceFiles.map(async (name) => ({
      file: `evals/${name}`, sha256: sha256(await readFile(new URL(name, import.meta.url))),
    })))
    const root = fileURLToPath(new URL('../', import.meta.url))
    const countBy = (key, values) => Object.fromEntries(values.map((value) => [value, foundation.registry.filter((entry) => entry[key] === value).length]))
    console.log(JSON.stringify({
      schema_version: CONTRACT_VERSION,
      purpose: command === 'validate' ? 'offline_contract_validation' : 'offline_smoke_preparation',
      outcome: 'passed',
      started_at: startedAt,
      finished_at: new Date().toISOString(),
      command: ['node', 'evals/cli.mjs', ...process.argv.slice(2)],
      runtime: { node: process.version, platform: process.platform, arch: process.arch },
      source_identity: sourceIdentity,
      inputs: foundation.identities.map((identity) => ({ ...identity, file: relative(root, identity.file) })),
      counts: {
        registry_designs: foundation.registry.length,
        groups: countBy('group', Object.keys(groups)),
        minimum_evidence_levels: countBy('minimum_level', ['unit', 'integration', 'browser']),
        statuses: countBy('status', ['not_run']),
        legacy_smoke_fixtures: foundation.fixtures.length,
        design_links: foundation.links.links.reduce((sum, entry) => sum + entry.design_ids.length, 0),
        application_tests_executed: 0,
        quality_scenes_executed: 0,
        model_calls: 0,
      },
      ...(prepared ? { preparation: { directory: output, ...prepared } } : {}),
    }, null, 2))
  }
} catch (error) {
  console.error(`Evaluation failed: ${error.message}`)
  process.exitCode = 1
}
