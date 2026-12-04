import { execFile } from 'node:child_process'
import { randomUUID } from 'node:crypto'
import { closeSync, constants, openSync, readSync } from 'node:fs'
import { open, realpath, rename, unlink } from 'node:fs/promises'
import { join, resolve } from 'node:path'
import { isatty } from 'node:tty'
import { fileURLToPath } from 'node:url'
import { promisify } from 'node:util'
import { dmxEnvironmentKey, parseConfig } from './local.mjs'

const exec = promisify(execFile)
const root = fileURLToPath(new URL('../', import.meta.url))
const KEY = 'OFFERFLOW_DMXAPI_API_KEY'
const SOURCE = 'OFFERFLOW_DMXAPI_CREDENTIAL_SOURCE'
const validKey = value => /^[A-Za-z0-9._~+/=-]{8,4096}$/.test(value)

async function privateApp(directory) {
  const path = join(await realpath(directory), '.env.app')
  try { await exec('git', ['check-ignore', '--quiet', '--', '.env.app'], { cwd: directory, timeout: 5000 }) }
  catch { throw new Error('.env.app must be Git-ignored and untracked; no key was read or written.') }
  const file = await open(path, constants.O_RDONLY | constants.O_NOFOLLOW)
  try {
    const info = await file.stat()
    if (!info.isFile() || info.nlink !== 1 || info.uid !== process.getuid()
      || (info.mode & 0o777) !== 0o600 || info.size > 128 * 1024) {
      throw new Error('.env.app must be an owned, regular, mode-0600 file of at most 128 KiB.')
    }
    const text = await file.readFile('utf8')
    return { path, text, config: parseConfig(text), ino: info.ino, dev: info.dev }
  } finally { await file.close() }
}

export async function credentialStatus(directory = root) {
  const { config } = await privateApp(directory)
  const source = config[SOURCE] ?? 'KEYCHAIN'
  return {
    credential_source: ['ENV', 'KEYCHAIN'].includes(source) ? source : 'INVALID',
    key_present: Object.hasOwn(config, KEY) && config[KEY] !== '',
    key_format_valid: typeof config[KEY] === 'string' && validKey(config[KEY]),
    external_enabled_by_this_command: false,
  }
}

export async function readEnvironmentCredential(directory = root) {
  const { config } = await privateApp(directory)
  return Buffer.from(dmxEnvironmentKey(config), 'ascii')
}

export async function saveEnvironmentCredential(value, directory = root, expected) {
  if (!Buffer.isBuffer(value) || !validKey(value.toString('utf8'))) throw new Error('DMX key format is invalid; the file was not changed.')
  const original = expected ?? await privateApp(directory)
  if (original.config[KEY]) throw new Error('A DMX key is already present; it was not displayed or overwritten.')
  const updates = new Map([[SOURCE, 'ENV'], [KEY, value.toString('ascii')]])
  const newline = original.text.includes('\r\n') ? '\r\n' : '\n'
  let next = original.text.replace(/^[ \t]*(OFFERFLOW_DMXAPI_CREDENTIAL_SOURCE|OFFERFLOW_DMXAPI_API_KEY)=[^\r\n]*/gm,
    (_, key) => {
      const replacement = `${key}=${updates.get(key)}`
      updates.delete(key)
      return replacement
    })
  for (const [key, val] of updates) {
    if (next && !next.endsWith('\n')) next += newline
    next += `${key}=${val}${newline}`
  }
  const temporary = join(directory, `.env.app.dmx-${randomUUID()}`)
  const file = await open(temporary, 'wx', 0o600)
  let installed = false
  try {
    await file.writeFile(next)
    await file.sync()
    await file.close()
    const current = await privateApp(directory)
    if (current.ino !== original.ino || current.dev !== original.dev || current.text !== original.text) {
      throw new Error('.env.app changed during key entry; no existing configuration was overwritten.')
    }
    await rename(temporary, original.path)
    installed = true
  } finally {
    await file.close()
    if (!installed) await unlink(temporary)
  }
}

function drain(input, fd) {
  let chunk, count = 0
  while ((chunk = input.read()) !== null) {
    count += chunk.length
    chunk.fill(0)
    if (count > 1024 * 1024) throw new Error('Terminal input cleanup exceeded its bound.')
  }
  const bytes = Buffer.alloc(4096)
  try {
    for (;;) {
      let size
      try { size = readSync(fd, bytes, 0, bytes.length, null) } catch (error) {
        if (error.code === 'EAGAIN' || error.code === 'EWOULDBLOCK') break
        throw new Error('Terminal input cleanup failed.')
      }
      bytes.fill(0)
      if (!size) break
      count += size
      if (count > 1024 * 1024) throw new Error('Terminal input cleanup exceeded its bound.')
    }
  } finally { bytes.fill(0) }
}

export async function hiddenKey({ input, output, signals, drainInput }, use) {
  if (!input.isTTY || !output.isTTY || input.readableEncoding || input.listenerCount('data') !== 0) {
    throw new Error('Key entry requires an interactive terminal; do not pipe a key or put it in a command.')
  }
  const priorRaw = input.isRaw === true
  const bytes = Buffer.alloc(4096)
  let length = 0, finished = false, accept, reject, value
  const entered = new Promise((resolve, fail) => { accept = resolve; reject = fail })
  const cancel = () => { if (!finished) { finished = true; reject(new Error('Key entry cancelled; no file was changed.')) } }
  const onData = chunk => {
    try {
      if (finished) return
      for (let index = 0; index < chunk.length; index++) {
        const byte = chunk[index]
        if ([3, 4, 27].includes(byte)) { cancel(); return }
        if (byte === 13 || byte === 10) {
          finished = true
          if (chunk.subarray(index + 1).some(next => next !== 13 && next !== 10)) {
            reject(new Error('Multiline input is not a DMX key; no file was changed.'))
          } else {
            value = Buffer.from(bytes.subarray(0, length))
            accept(value)
          }
          return
        }
        if (byte === 127 || byte === 8) { if (length) bytes[--length] = 0; continue }
        if (length === bytes.length) {
          finished = true
          reject(new Error('DMX key exceeds 4096 bytes; no file was changed.'))
          return
        }
        bytes[length++] = byte
      }
    } finally { chunk.fill(0) }
  }
  try {
    input.pause()
    input.setRawMode(true)
    drainInput()
    input.on('data', onData)
    input.once('end', cancel)
    input.once('close', cancel)
    input.once('error', cancel)
    for (const signal of ['SIGINT', 'SIGTERM', 'SIGHUP']) signals.once(signal, cancel)
    output.write('Paste the DMX API key here (hidden), then press Enter. Do not enter your Mac password. Ctrl-C cancels.\r\n')
    input.resume()
    return await use(await entered)
  } finally {
    bytes.fill(0); value?.fill(0)
    input.pause()
    input.off('data', onData); input.off('end', cancel); input.off('close', cancel); input.off('error', cancel)
    for (const signal of ['SIGINT', 'SIGTERM', 'SIGHUP']) signals.off(signal, cancel)
    try { drainInput() } finally { input.setRawMode(priorRaw) }
  }
}

async function main() {
  if (process.argv.length !== 3 || !['status', 'set-key'].includes(process.argv[2])) {
    throw new Error('Usage: node scripts/dmx-credentials.mjs status|set-key. Never pass the key as an argument.')
  }
  if (process.argv[2] === 'status') { console.log(JSON.stringify(await credentialStatus())); return }
  const original = await privateApp(root)
  if (original.config[KEY]) throw new Error('A DMX key is already present; use status to check its format. It was not overwritten.')
  if (!isatty(0) || !isatty(1)) throw new Error('Open a local terminal for hidden key entry; no piped input is accepted.')
  const fd = openSync('/dev/tty', constants.O_RDONLY | constants.O_NONBLOCK)
  try {
    await hiddenKey({
      input: process.stdin, output: process.stdout, signals: process,
      drainInput: () => drain(process.stdin, fd),
    }, value => saveEnvironmentCredential(value, root, original))
  } finally { closeSync(fd) }
  console.log('\nSaved DMX credentials in private .env.app; all other settings were preserved. No service or request was started.')
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  main().catch(error => {
    const message = error.code ? 'Private configuration access failed; check the file and permissions. No values were printed.' : error.message
    console.error(message)
    process.exitCode = 1
  })
}
