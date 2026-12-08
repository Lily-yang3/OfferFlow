import { execFileSync, spawnSync } from 'node:child_process'
import { mkdir, readFile, writeFile } from 'node:fs/promises'
import { cpus, release, totalmem } from 'node:os'
import { join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { sha256 } from './contracts.mjs'
import { LONG_TRANSCRIPT_LIMITS, longCharacterErrors } from './quality-text.mjs'

const root = fileURLToPath(new URL('../', import.meta.url)), script = fileURLToPath(import.meta.url)
const cases = ['disjoint_maximum', 'global_insertion_maximum']
const sources = ['evals/quality-benchmark.mjs', 'evals/quality-text.mjs', 'evals/contracts.mjs']
const sourceBinding = () => Promise.all(sources.map(async file => ({ file, sha256: sha256(await readFile(join(root, file))) })))
const save = (directory, name, value) => writeFile(join(directory, name), value, { flag: 'wx', mode: 0o600 })

function measure(id) {
  if (!cases.includes(id)) throw new Error('unknown synthetic benchmark case')
  const start = performance.now(), cpuStart = process.cpuUsage(), memoryBefore = process.memoryUsage()
  const points = Array.from({ length: LONG_TRANSCRIPT_LIMITS.normalized_code_points - (id === 'global_insertion_maximum' ? 1 : 0) },
    (_, index) => String.fromCodePoint(0xf0000 + index))
  const reference = points.join('')
  const hypothesis = id === 'disjoint_maximum'
    ? Array.from({ length: points.length }, (_, index) => String.fromCodePoint(0x100000 + index)).join('')
    : [...points.slice(0, 16384), '\ue000', ...points.slice(16384)].join('')
  const expected = id === 'disjoint_maximum' ? points.length : 1, alignedAt = performance.now()
  const result = longCharacterErrors(reference, hypothesis)
  const end = performance.now(), cpu = process.cpuUsage(cpuStart), memoryAfter = process.memoryUsage()
  const processUsage = process.resourceUsage()
  return {
    case: id, synthetic: true, expected_errors: expected, result, correct: result.errors === expected,
    oracle: id === 'disjoint_maximum' ? 'equal-length disjoint alphabets require one edit per reference code point'
      : 'one inserted code point gives distance at most one; the length difference gives distance at least one',
    inputs: { reference_sha256: sha256(reference), hypothesis_sha256: sha256(hypothesis),
      reference_utf16_units: reference.length, hypothesis_utf16_units: hypothesis.length,
      recipe: id === 'disjoint_maximum' ? 'U+F0000+i versus U+100000+i, i=0..32767'
        : 'U+F0000+i, i=0..32766; insert U+E000 at code-point offset 16384' },
    wall_ms: { generate: alignedAt - start, score: end - alignedAt, total: end - start },
    cpu_us: cpu, memory: { before: memoryBefore, after: memoryAfter, sampled_process_peak_rss_kib: processUsage.maxRSS },
    runtime: { node: process.version, v8: process.versions.v8, platform: process.platform, arch: process.arch, exec_argv: process.execArgv },
  }
}

async function main() {
  const args = process.argv.slice(2)
  if (args.length === 2 && args[0] === '--worker') {
    const result = measure(args[1])
    process.stdout.write(`${JSON.stringify(result)}\n`)
    process.exitCode = result.correct ? 0 : 1
    return
  }
  if (args.length !== 2 || args[0] !== '--out' || !args[1] || args[1].startsWith('--')) {
    throw new Error('Usage: node evals/quality-benchmark.mjs --out NEW_DIRECTORY')
  }
  const output = resolve(args[1]), started = new Date().toISOString(), before = await sourceBinding()
  const head = execFileSync('git', ['rev-parse', 'HEAD'], { cwd: root, encoding: 'utf8', timeout: 5000 }).trim()
  await mkdir(output, { mode: 0o700 })
  await save(output, 'started.json', `${JSON.stringify({ started_at: started, head, sources: before,
    synthetic: true, cases, per_child_timeout_ms: 30000, per_child_v8_old_space_mib: 256,
    environment: { platform: process.platform, arch: process.arch, os_release: release(),
      cpu_model: cpus()[0]?.model ?? null, logical_cpus: cpus().length, physical_memory_bytes: totalmem() } }, null, 2)}\n`)
  const records = []
  for (const id of cases) {
    const args = ['--max-old-space-size=256', script, '--worker', id], start = performance.now()
    const child = spawnSync(process.execPath, args, { cwd: root, encoding: 'utf8', timeout: 30000, killSignal: 'SIGKILL', maxBuffer: 1024 * 1024 })
    const streams = []
    for (const [stream, value] of [['stdout', child.stdout ?? ''], ['stderr', child.stderr ?? '']]) {
      const file = `${id}.${stream}.txt`
      await save(output, file, value); streams.push({ file, sha256: sha256(value), bytes: Buffer.byteLength(value) })
    }
    let result = null, parseError = null
    if (child.status === 0) {
      try { result = JSON.parse(child.stdout) }
      catch (error) {
        if (!(error instanceof SyntaxError)) throw error
        parseError = error.message
      }
    }
    records.push({ case: id, command: [process.execPath, ...args], exit_code: child.status, signal: child.signal,
      process_error: child.error ? { code: child.error.code ?? null, message: child.error.message } : null,
      parse_error: parseError, elapsed_process_wall_ms: performance.now() - start, streams, result })
  }
  const after = await sourceBinding(), stable = JSON.stringify(before) === JSON.stringify(after)
  const passed = stable && records.every(record => record.exit_code === 0 && record.process_error === null
    && record.parse_error === null && record.result?.correct === true)
  const report = { outcome: passed ? 'measured' : 'failed', started_at: started, completed_at: new Date().toISOString(),
    head, sources: before, sources_after: after, stable_sources: stable, cases: records,
    boundaries: ['Synthetic tool measurements, not real audio/model quality or an application SLA',
      'Sequential isolated children; 30-second hard timeout and 256 MiB V8 old-space cap per child, not an RSS cap',
      'Scoring wall time includes Unicode normalization and exact global distance; total also includes input generation',
      'CPU covers generation/scoring; RSS is process high-water mark sampled after scoring, not just mask memory',
      'No warmup, no throughput inference, no claim of worst-case wall time across all inputs or machines'] }
  const bytes = `${JSON.stringify(report, null, 2)}\n`
  await save(output, 'report.json', bytes)
  process.stdout.write(`${JSON.stringify({ outcome: report.outcome, report: join(output, 'report.json'), sha256: sha256(bytes) })}\n`)
  process.exitCode = passed ? 0 : 1
}

main().catch(error => { console.error(error.message); process.exitCode = 1 })
