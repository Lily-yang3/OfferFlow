import { constants } from 'node:fs'
import { createHash } from 'node:crypto'
import { lstat, mkdir, open, readdir, realpath, rm, writeFile } from 'node:fs/promises'
import { basename, dirname, join, resolve, sep } from 'node:path'

export const MEDIA_BASE_IMAGE = 'debian@sha256:65d15c0ac2dd6639a130a05ffaf36b9d60697ef8d07125d79aecaaa9871bc97b'
export const MEDIA_MANIFEST_SHA256 = 'a9bf60693a3928f2eb036a2a4e9af9b0eb70a1287f13df583157d165701e9142'
const suites = ['trixie', 'trixie-updates', 'trixie-security']
const roots = [{ name: 'ffmpeg', version: '7:7.1.5-0+deb13u1' }, { name: 'poppler-utils', version: '25.03.0-5+deb13u4' }]
const digest = value => createHash('sha256').update(value).digest('hex')
const requireThat = (condition, message) => { if (!condition) throw new Error(message) }
const shape = (value, fields) => requireThat(value && typeof value === 'object' && !Array.isArray(value)
  && Object.keys(value).length === fields.length && fields.every(field => Object.hasOwn(value, field)), 'Invalid media manifest fields')
const hash = value => requireThat(typeof value === 'string' && /^[a-f0-9]{64}$/.test(value), 'Invalid media SHA256')

export function validateMediaManifest(manifest) {
  shape(manifest, ['schema_version', 'platform', 'base_image', 'dockerfile_sha256', 'root_packages', 'files', 'total_bytes'])
  requireThat(manifest.schema_version === 'offerflow-media-bundle/1' && manifest.platform === 'linux/arm64'
    && manifest.base_image === MEDIA_BASE_IMAGE, 'Unsupported media bundle version, platform or base')
  hash(manifest.dockerfile_sha256)
  requireThat(JSON.stringify(manifest.root_packages) === JSON.stringify(roots), 'Fixed FFmpeg/Poppler versions do not match')
  requireThat(Array.isArray(manifest.files) && manifest.files.length >= 8 && manifest.files.length <= 400, 'Invalid media artifact count')
  const paths = new Set(), packages = new Set()
  let total = 0
  for (const file of manifest.files) {
    shape(file, ['path', 'role', 'source_url', 'size', 'sha256', 'package'])
    requireThat(typeof file.path === 'string' && file.path.length <= 300, 'Invalid media relative path')
    const parts = file.path.split('/'), suite = parts[0]
    requireThat(parts.length >= 3 && suites.includes(suite)
      && parts.every(part => /^[A-Za-z0-9][A-Za-z0-9._+~:-]*$/.test(part)), 'Media path must stay inside its relative suite directory')
    requireThat(!paths.has(file.path), 'Duplicate media artifact path')
    paths.add(file.path)
    requireThat(Number.isSafeInteger(file.size) && file.size > 0 && file.size <= 32 * 1024 * 1024, 'Invalid media artifact size')
    hash(file.sha256)
    requireThat(['package', 'inrelease', 'index'].includes(file.role), 'Invalid media artifact role')
    const url = new URL(file.source_url), archive = suite === 'trixie-security' ? 'debian-security' : 'debian'
    requireThat(url.protocol === 'https:' && url.hostname === 'deb.debian.org' && !url.port && !url.username && !url.password
      && !url.search && !url.hash && decodeURIComponent(url.pathname) === `/${archive}/${parts.slice(1).join('/')}`,
    'Media source must be the exact official Debian artifact URL')
    if (file.role === 'package') {
      shape(file.package, ['name', 'version', 'architecture'])
      const { name, version, architecture } = file.package
      requireThat(typeof name === 'string' && typeof version === 'string'
        && /^[a-z0-9][a-z0-9+.-]{0,100}$/.test(name) && /^[0-9][A-Za-z0-9.+:~_-]{0,100}$/.test(version)
        && ['all', 'arm64'].includes(architecture) && parts[1] === 'pool'
        && basename(file.path) === `${name}_${version.split(':').at(-1)}_${architecture}.deb`, 'Package identity does not match its fixed path')
      requireThat(!packages.has(name), 'Duplicate media package identity')
      packages.add(name)
    } else {
      const expected = file.role === 'inrelease' ? `${suite}/dists/${suite}/InRelease` : `${suite}/dists/${suite}/main/binary-arm64/Packages.xz`
      requireThat(file.package === null && file.path === expected, 'Unexpected signed metadata path')
    }
    total += file.size
  }
  for (const suite of suites) {
    requireThat(paths.has(`${suite}/dists/${suite}/InRelease`) && paths.has(`${suite}/dists/${suite}/main/binary-arm64/Packages.xz`),
      'Every suite requires its pinned InRelease and package index')
  }
  for (const root of roots) requireThat(manifest.files.some(file => file.package?.name === root.name && file.package.version === root.version),
    'Fixed root package is missing')
  requireThat(total === manifest.total_bytes && total <= 256 * 1024 * 1024, 'Media bundle byte total does not match')
  return manifest
}

async function directory(path) {
  requireThat((await lstat(path)).isDirectory() && await realpath(path) === path, 'Media directories cannot be symlinks or escape their supplied root')
}

async function regularBytes(path, limit) {
  requireThat(await realpath(path) === path, 'Media files cannot traverse symlinks')
  const handle = await open(path, constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK)
  try {
    const info = await handle.stat()
    requireThat(info.isFile() && info.size <= limit, 'Expected a bounded regular media input')
    const buffer = Buffer.alloc(limit + 1)
    let length = 0
    while (length < buffer.length) {
      const { bytesRead } = await handle.read(buffer, length, buffer.length - length, length)
      if (!bytesRead) break
      length += bytesRead
    }
    requireThat(length <= limit, 'Media input grew past its declared bound')
    return buffer.subarray(0, length)
  } finally { await handle.close() }
}

export async function loadMediaManifest(root) {
  const bytes = await regularBytes(join(resolve(root), 'ops/media-verifier.manifest.json'), 256 * 1024)
  requireThat(digest(bytes) === MEDIA_MANIFEST_SHA256, 'Pinned media manifest mismatch; no download or replacement was attempted')
  const manifest = validateMediaManifest(JSON.parse(bytes))
  const dockerfile = await regularBytes(join(resolve(root), 'ops/media-verifier.Dockerfile'), 16 * 1024)
  requireThat(digest(dockerfile) === manifest.dockerfile_sha256, 'Pinned offline Dockerfile mismatch; no build was started')
  return manifest
}

async function artifact(root, file) {
  const bytes = await regularBytes(join(root, file.path), file.size)
  requireThat(bytes.length === file.size && digest(bytes) === file.sha256, `Media artifact size/checksum mismatch: ${file.path}`)
  return bytes
}

export async function verifyMediaTree(source, manifest) {
  const fixed = validateMediaManifest(structuredClone(manifest)), root = resolve(source)
  await directory(root)
  const paths = new Set(fixed.files.map(file => file.path)), directories = new Set()
  for (const path of paths) {
    let parent = dirname(path)
    while (parent !== '.') { directories.add(parent); parent = dirname(parent) }
  }
  const found = new Set()
  const walk = async (path, prefix = '') => {
    await directory(path)
    for (const entry of await readdir(path, { withFileTypes: true })) {
      const name = prefix ? `${prefix}/${entry.name}` : entry.name
      requireThat(!entry.isSymbolicLink(), 'Unexpected symlink in media bundle')
      if (entry.isDirectory()) {
        requireThat(directories.has(name), `Unexpected media directory: ${name}`)
        await walk(join(path, entry.name), name)
      } else {
        requireThat(entry.isFile() && paths.has(name), `Unexpected media file: ${name}`)
        found.add(name)
      }
    }
  }
  await walk(root)
  requireThat(found.size === paths.size, 'Media bundle is incomplete; supply the exact offline files, no download was attempted')
  for (const file of fixed.files) await artifact(root, file)
  return { files_verified: fixed.files.length, bytes_verified: fixed.total_bytes,
    platform: fixed.platform, base_image: fixed.base_image,
    signatures: 'InRelease signature and Valid-Until checks are enforced by the subsequent offline APT build, not this hash-only check' }
}

export async function importMediaTree(source, destination, manifest) {
  const fixed = validateMediaManifest(structuredClone(manifest)), from = resolve(source), to = resolve(destination)
  const nested = (parent, child) => child === parent || child.startsWith(parent + sep)
  requireThat(!nested(from, to) && !nested(to, from), 'Source and destination media trees must not overlap')
  await directory(dirname(to))
  await verifyMediaTree(from, fixed)
  await mkdir(to, { mode: 0o700 })
  const created = await lstat(to)
  try {
    const directories = new Set()
    for (const file of fixed.files) {
      const bytes = await artifact(from, file)
      let parent = to
      for (const part of file.path.split('/').slice(0, -1)) {
        parent = join(parent, part)
        if (!directories.has(parent)) { await mkdir(parent, { mode: 0o700 }); directories.add(parent) }
        await directory(parent)
      }
      await writeFile(join(to, file.path), bytes, { flag: 'wx', mode: 0o600 })
    }
    return await verifyMediaTree(to, fixed)
  } catch (error) {
    const current = await lstat(to)
    requireThat(current.isDirectory() && current.ino === created.ino && current.dev === created.dev, 'Import failed and target ownership changed; cleanup refused')
    await rm(to, { recursive: true, force: false })
    throw error
  }
}

export async function mediaCacheDirectory(root) {
  const workspace = resolve(root), cache = join(workspace, '.cache')
  await directory(workspace)
  try { await mkdir(cache, { mode: 0o700 }) }
  catch (error) { if (error.code !== 'EEXIST') throw error }
  await directory(cache)
  return join(cache, 'media-verifier')
}
