import { spawn } from 'node:child_process'
import { open } from 'node:fs/promises'
import { setTimeout as delay } from 'node:timers/promises'

function groupExists(pid) {
  try {
    process.kill(-pid, 0)
    return true
  } catch (error) {
    if (error.code === 'ESRCH') return false
    throw error
  }
}

function signalGroup(pid, signal) {
  try {
    process.kill(-pid, signal)
  } catch (error) {
    if (error.code !== 'ESRCH') throw error
  }
}

export async function captureProcess({ executable, args, cwd, env, timeoutMs, stdout, stderr, signal }) {
  if (!['darwin', 'linux'].includes(process.platform)) throw new Error('Local runner requires POSIX process-group cleanup')
  if (!Number.isSafeInteger(timeoutMs) || timeoutMs < 1) throw new Error('Invalid process timeout')
  const out = await open(stdout, 'wx', 0o600)
  let err
  try {
    err = await open(stderr, 'wx', 0o600)
    const startedAt = new Date().toISOString()
    const started = performance.now()
    if (signal?.aborted) {
      return { started_at: startedAt, finished_at: new Date().toISOString(), duration_ms: 0, pid: null,
        exit_code: null, signal: null, outcome: 'interrupted', interruption: String(signal.reason) }
    }
    let interruption
    let timer
    let escalation
    let cleanupError
    let spawnError
    const child = spawn(executable, args, { cwd, env, shell: false, detached: true, stdio: ['ignore', out.fd, err.fd] })
    const terminate = (reason) => {
      if (interruption) return
      interruption = reason
      if (!child.pid) return
      try { signalGroup(child.pid, 'SIGTERM') } catch (error) { cleanupError = error.message }
      escalation = setTimeout(() => {
        try { signalGroup(child.pid, 'SIGKILL') } catch (error) { cleanupError = error.message }
      }, 250)
    }
    const abort = () => terminate(`interrupted:${String(signal.reason)}`)
    signal?.addEventListener('abort', abort, { once: true })
    if (signal?.aborted) abort()
    timer = setTimeout(() => terminate('timeout'), timeoutMs)
    const result = await new Promise((resolve) => {
      child.once('error', (error) => { spawnError = { code: error.code, message: error.message } })
      child.once('close', (code, exitSignal) => resolve({ code, signal: exitSignal }))
    })
    clearTimeout(timer)
    signal?.removeEventListener('abort', abort)
    // A successful parent must not leave a writer or test JVM behind.
    if (child.pid && groupExists(child.pid)) {
      terminate('orphaned_children')
      await delay(300)
      if (groupExists(child.pid)) {
        signalGroup(child.pid, 'SIGKILL')
        await delay(100)
        if (groupExists(child.pid)) cleanupError = 'Owned process group still exists after SIGKILL'
      }
    }
    clearTimeout(escalation)
    const outcome = cleanupError ? 'cleanup_error'
      : interruption === 'timeout' ? 'timeout'
        : interruption?.startsWith('interrupted:') ? 'interrupted'
          : interruption ?? (spawnError ? 'spawn_error' : result.signal ? 'signalled' : result.code === 0 ? 'succeeded' : 'nonzero_exit')
    return {
      started_at: startedAt, finished_at: new Date().toISOString(), duration_ms: Math.round(performance.now() - started),
      pid: child.pid ?? null, exit_code: result.code, signal: result.signal, outcome,
      ...(interruption ? { interruption } : {}),
      ...(spawnError ? { error: spawnError } : {}),
      ...(cleanupError ? { cleanup_error: cleanupError } : {}),
    }
  } finally {
    await out.close()
    if (err) await err.close()
  }
}
