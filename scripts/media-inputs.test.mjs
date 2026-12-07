import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import { createHash } from 'node:crypto'
import { copyFile, mkdir, mkdtemp, readFile, rm, stat, symlink, unlink, writeFile } from 'node:fs/promises'
import { dirname, join } from 'node:path'
import { test } from 'node:test'
import { fileURLToPath } from 'node:url'
import { importMediaTree, loadMediaManifest, MEDIA_BASE_IMAGE, mediaCacheDirectory, validateMediaManifest, verifyMediaTree } from './media-inputs.mjs'

const root = fileURLToPath(new URL('../', import.meta.url))
const digest = value => createHash('sha256').update(value).digest('hex')
async function temporary(action) {
  await mkdir(join(root, '.cache'), { recursive: true })
  const directory = await mkdtemp(join(root, '.cache/media-inputs-test-'))
  try { return await action(directory) }
  finally { await rm(directory, { recursive: true, force: false }) }
}
function vector() {
  const roots = [{ name: 'ffmpeg', version: '7:7.1.5-0+deb13u1' }, { name: 'poppler-utils', version: '25.03.0-5+deb13u4' }]
  const files = roots.map(item => ({
    path: `trixie/pool/main/${item.name[0]}/${item.name}/${item.name}_${item.version.split(':').at(-1)}_arm64.deb`,
    role: 'package', package: { ...item, architecture: 'arm64' },
  }))
  for (const suite of ['trixie', 'trixie-updates', 'trixie-security']) {
    files.push({ path: `${suite}/dists/${suite}/InRelease`, role: 'inrelease', package: null },
      { path: `${suite}/dists/${suite}/main/binary-arm64/Packages.xz`, role: 'index', package: null })
  }
  const bytes = Buffer.from('synthetic file bytes, not a Debian package or signature')
  for (const file of files) Object.assign(file, { size: bytes.length, sha256: digest(bytes),
    source_url: `https://deb.debian.org/${file.path.startsWith('trixie-security/') ? 'debian-security' : 'debian'}/${file.path.split('/').slice(1).join('/')}` })
  return { bytes, manifest: { schema_version: 'offerflow-media-bundle/1', platform: 'linux/arm64', base_image: MEDIA_BASE_IMAGE,
    dockerfile_sha256: digest('synthetic dockerfile'), root_packages: roots, files, total_bytes: files.length * bytes.length } }
}
async function tree(path, { bytes, manifest }) {
  await mkdir(path)
  for (const file of manifest.files) {
    await mkdir(dirname(join(path, file.path)), { recursive: true })
    await writeFile(join(path, file.path), bytes)
  }
}
async function codeCopy(target) {
  for (const file of ['scripts/assets.mjs', 'scripts/media-inputs.mjs', 'scripts/local.mjs',
    'ops/media-verifier.manifest.json', 'ops/media-verifier.Dockerfile']) {
    await mkdir(dirname(join(target, file)), { recursive: true })
    await copyFile(join(root, file), join(target, file))
  }
}

test('portable manifest rejects traversal, foreign origins, duplicate files, altered versions and missing signed indexes', () => {
  const mutate = action => { const { manifest } = vector(); action(manifest); return manifest }
  assert.throws(() => validateMediaManifest(mutate(m => { m.files[0].path = 'trixie/../outside.deb' })), /relative suite/)
  assert.throws(() => validateMediaManifest(mutate(m => { m.files[0].source_url = 'https://example.test/bytes' })), /official Debian/)
  assert.throws(() => validateMediaManifest(mutate(m => { m.files[1] = m.files[0] })), /Duplicate/)
  assert.throws(() => validateMediaManifest(mutate(m => { m.root_packages[0].version = 'latest' })), /Fixed FFmpeg/)
  assert.throws(() => validateMediaManifest(mutate(m => { m.files[0].package.version = '7:0.0.0' })), /fixed path/)
  assert.throws(() => validateMediaManifest(mutate(m => { m.files = m.files.filter(file => file.role !== 'inrelease') })), /artifact count/)
  assert.throws(() => validateMediaManifest(mutate(m => { m.total_bytes++ })), /byte total/)
})

test('fresh local import preserves relative layout, copies bytes privately and never overwrites an existing target', async () => temporary(async directory => {
  const data = vector(), source = join(directory, 'source'), target = join(directory, 'different-root/cache')
  await tree(source, data); await mkdir(dirname(target))
  const result = await importMediaTree(source, target, data.manifest)
  assert.equal(result.files_verified, data.manifest.files.length)
  assert.equal(result.bytes_verified, data.manifest.total_bytes)
  assert.equal((await stat(target)).mode & 0o777, 0o700)
  for (const file of data.manifest.files) {
    assert.equal(digest(await readFile(join(source, file.path))), file.sha256)
    assert.equal(digest(await readFile(join(target, file.path))), file.sha256)
    assert.equal((await stat(join(target, file.path))).mode & 0o777, 0o600)
  }
  await assert.rejects(() => importMediaTree(source, target, data.manifest), { code: 'EEXIST' })
  assert.equal((await verifyMediaTree(target, data.manifest)).files_verified, data.manifest.files.length)
  await assert.rejects(() => importMediaTree(source, join(source, 'nested'), data.manifest), /overlap/)
}))

test('corrupt or incomplete inputs fail before creating an import target', async () => temporary(async directory => {
  const data = vector(), source = join(directory, 'source'), target = join(directory, 'target')
  await tree(source, data)
  const changed = Buffer.from(data.bytes); changed[0] ^= 1
  await writeFile(join(source, data.manifest.files[0].path), changed)
  await assert.rejects(() => importMediaTree(source, target, data.manifest), /checksum mismatch/)
  await assert.rejects(() => stat(target), { code: 'ENOENT' })
  await unlink(join(source, data.manifest.files[0].path))
  await assert.rejects(() => verifyMediaTree(source, data.manifest), /incomplete/)
}))

test('unexpected files and directories cannot be included in the Docker build context', async () => temporary(async directory => {
  const data = vector(), source = join(directory, 'source')
  await tree(source, data)
  await writeFile(join(source, '.env.synthetic'), 'synthetic secret-shaped extra, never a real credential')
  await assert.rejects(() => verifyMediaTree(source, data.manifest), /Unexpected media file/)
  await unlink(join(source, '.env.synthetic'))
  await mkdir(join(source, 'unlisted'))
  await assert.rejects(() => verifyMediaTree(source, data.manifest), /Unexpected media directory/)
}))

test('file, directory and cache-parent symlinks are rejected rather than read or written through', async () => temporary(async directory => {
  const data = vector(), source = join(directory, 'source')
  await tree(source, data)
  const first = join(source, data.manifest.files[0].path), outside = join(directory, 'outside')
  await writeFile(outside, data.bytes)
  await unlink(first); await symlink(outside, first)
  await assert.rejects(() => verifyMediaTree(source, data.manifest), /symlink/)
  const alias = join(directory, 'source-link'); await symlink(source, alias)
  await assert.rejects(() => verifyMediaTree(alias, data.manifest), /symlinks/)
  const fakeRoot = join(directory, 'repo'); await mkdir(fakeRoot); await symlink(source, join(fakeRoot, '.cache'))
  await assert.rejects(() => mediaCacheDirectory(fakeRoot), /symlinks/)
  assert.equal(digest(await readFile(outside)), digest(data.bytes))
}))

test('repository manifest and offline Dockerfile are independently pinned, with no legacy absolute path dependency', async () => temporary(async directory => {
  await codeCopy(directory)
  const manifest = await loadMediaManifest(directory)
  assert.ok(manifest.files.every(file => !file.path.startsWith('/') && !file.path.includes('.cache')))
  const file = join(directory, 'ops/media-verifier.manifest.json'), original = await readFile(file)
  await writeFile(file, Buffer.concat([original, Buffer.from('\n')]))
  await assert.rejects(() => loadMediaManifest(directory), /manifest mismatch/)
  await writeFile(file, original)
  await writeFile(join(directory, 'ops/media-verifier.Dockerfile'), 'FROM unreviewed:latest\n')
  await assert.rejects(() => loadMediaManifest(directory), /Dockerfile mismatch/)
}))

test('assets preparation CLI rejects incomplete local inputs and bad options without Docker or private configuration', async () => temporary(async directory => {
  await codeCopy(directory)
  const command = (...args) => spawnSync(process.execPath, [join(directory, 'scripts/assets.mjs'), ...args],
    { cwd: directory, encoding: 'utf8', timeout: 5000, env: { PATH: '/nonexistent', HOME: directory } })
  let child = command('prepare-inspector', '--download', 'forbidden')
  assert.equal(child.status, 1); assert.match(child.stderr, /neither command downloads/)
  await mkdir(join(directory, 'incomplete-source'))
  child = command('prepare-inspector', '--from', join(directory, 'incomplete-source'))
  assert.equal(child.status, 1); assert.match(child.stderr, /incomplete/)
  await assert.rejects(() => stat(join(directory, '.cache/media-verifier')), { code: 'ENOENT' })
  child = command('build-inspector', '--unexpected')
  assert.equal(child.status, 1); assert.match(child.stderr, /takes no arguments/)
  for (const name of ['.env', '.env.app', '.env.assets']) await assert.rejects(() => stat(join(directory, name)), { code: 'ENOENT' })
}))
