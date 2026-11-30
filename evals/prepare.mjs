import { mkdir, writeFile } from 'node:fs/promises'
import { join } from 'node:path'
import { CONTRACT_VERSION, ContractError, location, sha256, validateDesignLinks, validateFixture, validateFixtures, verifyLoadedSnapshot } from './contracts.mjs'

export function toRunInput(fixture, where = location('<fixture>')) {
  validateFixture(fixture, where)
  if (!['review.create', 'plan.propose'].includes(fixture.request.operation)) return null

  const owned = (owner, field) => {
    if (owner !== fixture.principal.user_id) {
      throw new ContractError({ ...where, field }, 'foreign synthetic state cannot be promoted to run input')
    }
  }
  const documents = (fixture.given.documents ?? []).map((document, index) => {
    owned(document.owner_id, `$["given"]["documents"][${index}]["owner_id"]`)
    return {
      id: document.id, version: document.version, kind: document.kind,
      segments: document.segments.map(({ id, text }) => ({ id, text })),
    }
  })
  const input = {
    user_request: fixture.request.goal,
    documents,
    evidence: (fixture.given.evidence ?? []).map(({ id, document_id, document_version, segment_id }) => ({ id, document_id, document_version, segment_id })),
  }
  if (fixture.given.calendar) {
    const calendar = fixture.given.calendar
    owned(calendar.owner_id, '$["given"]["calendar"]["owner_id"]')
    input.calendar = {
      timezone: calendar.timezone,
      availability: calendar.availability.map(({ start_at, end_at }) => ({ start_at, end_at })),
      events: calendar.events.map(({ title, kind, start_at, end_at }) => ({ title, kind, start_at, end_at })),
    }
  }
  if (fixture.given.tasks) {
    input.tasks = fixture.given.tasks.map(({ title, duration_minutes, deadline_at }) => ({ title, duration_minutes, deadline_at }))
  }
  return input
}

export async function prepareFiles(foundation, output) {
  // Recheck the batch as well as each conversion before writing, including API callers.
  const batch = structuredClone(foundation)
  const fixtures = validateFixtures(batch.fixtureEntries)
  validateDesignLinks(batch.links, batch.registry, fixtures)
  const prepared = batch.fixtureEntries.map(({ value: fixture, location: where }) => ({ fixture, input: toRunInput(fixture, where) }))
  verifyLoadedSnapshot(foundation, batch)
  await mkdir(output, { mode: 0o700 })
  await Promise.all(['inputs', 'control', 'gold'].map((name) => mkdir(join(output, name), { mode: 0o700 })))
  const emitted = []
  const write = async (name, content) => {
    await writeFile(join(output, name), content, { flag: 'wx', mode: 0o600 })
    emitted.push({ file: name, bytes: Buffer.byteLength(content), sha256: sha256(content) })
  }
  const cases = []
  for (const { fixture, input } of prepared) {
    const inputFile = input === null ? null : `inputs/${fixture.case_id}.json`
    if (inputFile !== null) await write(inputFile, `${JSON.stringify(input, null, 2)}\n`)
    cases.push({ case_id: fixture.case_id, input_file: inputFile })
  }
  const controls = prepared.map(({ fixture }) => ({
    schema_version: fixture.schema_version, case_id: fixture.case_id, suite: fixture.suite,
    description: fixture.description, fixture_kind: fixture.fixture_kind, split: fixture.split,
    provenance: fixture.provenance, limitations: fixture.limitations, clock: fixture.clock,
    principal: fixture.principal, request: fixture.request, given: fixture.given,
  }))
  await write('control/fixtures.jsonl', `${controls.map((entry) => JSON.stringify(entry)).join('\n')}\n`)
  await write('gold/oracles.jsonl', `${prepared.map(({ fixture }) => JSON.stringify({ case_id: fixture.case_id, expected: fixture.expected })).join('\n')}\n`)
  const manifest = {
    schema_version: CONTRACT_VERSION,
    purpose: 'synthetic_smoke_preparation_only',
    source_binding: 'verified_load_snapshot',
    sources: batch.identities,
    cases,
    files: emitted,
    boundary: 'Only inputs/ contains candidate run inputs. Never expose control/, gold/, source fixtures, or this manifest to a model/agent. No application authorization has been established.',
  }
  await writeFile(join(output, 'manifest.json'), `${JSON.stringify(manifest, null, 2)}\n`, { flag: 'wx', mode: 0o600 })
  return { fixtures: cases.length, run_inputs: cases.filter((entry) => entry.input_file !== null).length, control_only: cases.filter((entry) => entry.input_file === null).length }
}
