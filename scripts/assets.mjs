import { createHash, randomBytes } from 'node:crypto'
import { execFile } from 'node:child_process'
import { readFile, realpath, stat, writeFile } from 'node:fs/promises'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'
import { promisify } from 'node:util'
import { setTimeout as delay } from 'node:timers/promises'
import { assertPortFree, checkedPort, parseConfig } from './local.mjs'
import { importMediaTree, loadMediaManifest, MEDIA_BASE_IMAGE, MEDIA_MANIFEST_SHA256, mediaCacheDirectory, verifyMediaTree } from './media-inputs.mjs'

const exec = promisify(execFile)
const root = await realpath(fileURLToPath(new URL('../', import.meta.url)))
const workspace = createHash('sha256').update(root).digest('hex').slice(0, 12)
const project = `offerflow-${workspace}-assets`
const container = `${project}-storage-1`
const image = 'rustfs/rustfs@sha256:cbe0f3db10595b7b5a9020f80b31430e9d92f69db7914e2d11fc5c14add0c25d'
const inspectorTag = `offerflow-inspector-${workspace}:v1`
const docker = (args, options = {}) => exec('docker', ['--context', 'desktop-linux', ...args],
  { cwd: root, timeout: 15_000, maxBuffer: 1024 * 1024, ...options })

async function inspectedImage(name, digest) {
  const info = JSON.parse((await docker(['image', 'inspect', name, '--format', '{{json .}}'])).stdout)
  if (info.Os !== 'linux' || info.Architecture !== 'arm64' || (digest && !info.RepoDigests.includes(digest))) {
    throw new Error('Expected the fixed, already installed arm64 image. No pull was attempted.')
  }
  return info
}

async function privateConfig() {
  const path = join(root, '.env.assets')
  const info = await stat(path)
  if (await realpath(path) !== path || !info.isFile() || (info.mode & 0o077) !== 0) throw new Error('.env.assets must be a private workspace-owned file.')
  const values = parseConfig(await readFile(path, 'utf8'))
  const port = checkedPort(values.OFFERFLOW_ASSETS_PORT, 9007)
  if (values.OFFERFLOW_ASSETS_ENDPOINT !== `http://127.0.0.1:${port}` || !values.OFFERFLOW_ASSETS_ACCESS_KEY ||
      !values.OFFERFLOW_ASSETS_SECRET_KEY || values.OFFERFLOW_ASSETS_BUCKET !== `offerflow-${workspace}-originals`) {
    throw new Error('Storage configuration must target this workspace and its explicit loopback endpoint. No values were printed.')
  }
  return { port, env: { ...process.env, ...values, OFFERFLOW_ASSETS_PROJECT: project, OFFERFLOW_WORKSPACE_ID: workspace } }
}

async function owned(kind, name) {
  const names = (await docker([kind, 'ls', ...(kind === 'container' ? ['-a'] : []), '--format', '{{.Name' + (kind === 'container' ? 's' : '') + '}}'])).stdout
  if (!names.trim().split('\n').includes(name)) return null
  const info = JSON.parse((await docker([kind, 'inspect', name, '--format', '{{json .}}'])).stdout)
  const labels = kind === 'container' ? info.Config.Labels : info.Labels
  if (labels?.['dev.offerflow.workspace'] !== workspace || labels?.['com.docker.compose.project'] !== project) {
    throw new Error(`Refusing ${name}: workspace ownership does not match.`)
  }
  return info
}

async function ready(info, port) {
  const bindings = info?.NetworkSettings.Ports['9000/tcp']
  if (!info?.State.Running || bindings?.length !== 1 || bindings[0].HostIp !== '127.0.0.1' || bindings[0].HostPort !== String(port)) return false
  try {
    const response = await fetch(`http://127.0.0.1:${port}/`, { signal: AbortSignal.timeout(3000) })
    return response.status === 403 && (await response.text()).includes('<Code>AccessDenied</Code>')
  } catch (error) {
    if (error instanceof TypeError || error.name === 'TimeoutError') return false
    throw error
  }
}

async function main(command, args) {
  if (['prepare-inspector', 'verify-inspector-inputs'].includes(command)) {
    if (command === 'prepare-inspector' ? args.length !== 2 || args[0] !== '--from' || !args[1] : args.length !== 0) {
      throw new Error('Use prepare-inspector --from EXISTING_LOCAL_DIRECTORY or verify-inspector-inputs; neither command downloads files.')
    }
    const manifest = await loadMediaManifest(root)
    const target = command === 'prepare-inspector' ? await mediaCacheDirectory(root) : join(root, '.cache/media-verifier')
    const result = command === 'prepare-inspector' ? await importMediaTree(args[1], target, manifest) : await verifyMediaTree(target, manifest)
    console.log(JSON.stringify({ ...result, manifest_sha256: MEDIA_MANIFEST_SHA256, downloaded: false }))
    return
  }
  if (command === 'build-inspector') {
    if (args.length !== 0) throw new Error('build-inspector takes no arguments')
    const manifest = await loadMediaManifest(root)
    await verifyMediaTree(join(root, '.cache/media-verifier'), manifest)
    await inspectedImage(MEDIA_BASE_IMAGE, MEDIA_BASE_IMAGE)
    let result
    try {
      result = await docker(['build', '--pull=false', '--network=none', '--platform=linux/arm64', '--no-cache', '--force-rm',
        '--label', `dev.offerflow.workspace=${workspace}`, '--tag', inspectorTag,
        '--file', join(root, 'ops/media-verifier.Dockerfile'), join(root, '.cache/media-verifier')],
      { timeout: 600_000, maxBuffer: 8 * 1024 * 1024, env: { ...process.env, DOCKER_BUILDKIT: '0' } })
    } catch (error) {
      if (typeof error.stdout === 'string') process.stdout.write(error.stdout)
      throw error
    }
    process.stdout.write(result.stdout)
    process.stderr.write(result.stderr)
    const built = await inspectedImage(inspectorTag)
    console.log(JSON.stringify({ inspector_image: built.Id, size: built.Size, manifest_sha256: MEDIA_MANIFEST_SHA256, downloaded_by_build: false }))
    return
  }
  if (command === 'init') {
    const inspector = await inspectedImage(inspectorTag)
    if (inspector.Config.Labels?.['dev.offerflow.workspace'] !== workspace) throw new Error('Inspector image belongs to another workspace.')
    await writeFile(join(root, '.env.assets'), [
      'OFFERFLOW_ASSETS_ENABLED=true', 'OFFERFLOW_ASSETS_PORT=9007', 'OFFERFLOW_ASSETS_ENDPOINT=http://127.0.0.1:9007',
      `OFFERFLOW_ASSETS_BUCKET=offerflow-${workspace}-originals`, `OFFERFLOW_ASSETS_ACCESS_KEY=${randomBytes(12).toString('hex')}`,
      `OFFERFLOW_ASSETS_SECRET_KEY=${randomBytes(32).toString('hex')}`, `OFFERFLOW_ASSETS_SPOOL_DIRECTORY=${join(root, '.cache/assets-spool')}`,
      `OFFERFLOW_ASSETS_INSPECTOR_IMAGE=${inspector.Id}`, 'OFFERFLOW_ASSETS_DOCKER_CONTEXT=desktop-linux',
      `OFFERFLOW_ASSETS_WORKSPACE_ID=${workspace}`, '',
    ].join('\n'), { flag: 'wx', mode: 0o600 })
    console.log('Created private .env.assets; no existing credentials, data or services changed.')
    return
  }
  if (!['storage', 'status', 'stop-storage'].includes(command)) throw new Error('Usage: node scripts/assets.mjs prepare-inspector --from DIRECTORY | verify-inspector-inputs | build-inspector | init | storage | status | stop-storage')
  const settings = await privateConfig()
  const current = await owned('container', container)
  if (command === 'status') {
    console.log(JSON.stringify({ container, state: current?.State.Status ?? 'absent', s3_responding: await ready(current, settings.port),
      endpoint: `127.0.0.1:${settings.port}`, console_published: false }))
    return
  }
  if (command === 'stop-storage') {
    if (current?.State.Running) await docker(['stop', '--time', '30', container], { timeout: 40_000 })
    console.log('Owned original storage stopped or already stopped/absent. No volume or marker was removed.')
    return
  }
  await inspectedImage(image, image)
  await owned('volume', `${project}_originals`)
  if (current?.State.Running && !await ready(current, settings.port)) throw new Error('Existing storage is not responding on its owned port; inspect it rather than replacing it.')
  if (!current?.State.Running) await assertPortFree(settings.port)
  const compose = ['compose', '--project-name', project, '--file', join(root, 'compose.assets.yaml'), '--env-file', join(root, '.env.assets')]
  await docker([...compose, 'config', '--quiet'], { env: settings.env })
  await docker([...compose, 'up', '-d', '--pull', 'never'], { env: settings.env, timeout: 60_000 })
  for (let attempt = 0; attempt < 60; attempt++) {
    if (await ready(await owned('container', container), settings.port)) {
      console.log(`Private S3 responds on 127.0.0.1:${settings.port}; no console or public binding. Existing data preserved.`)
      return
    }
    await delay(1000)
  }
  throw new Error('Owned storage readiness timed out; inspect its logs. No automatic restart was started.')
}

main(process.argv[2], process.argv.slice(3)).catch((error) => { console.error(error.message); process.exitCode = 1 })
