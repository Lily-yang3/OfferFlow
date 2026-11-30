import { randomBytes } from 'node:crypto'
import { access, writeFile } from 'node:fs/promises'
import { fileURLToPath } from 'node:url'

const root = new URL('../', import.meta.url)
const paths = ['.env', '.env.app'].map((name) => new URL(name, root))

for (const path of paths) {
  try {
    await access(path)
  } catch (error) {
    if (error.code === 'ENOENT') continue
    throw error
  }
  throw new Error(`${fileURLToPath(path)} already exists. Existing credentials will not be overwritten.`)
}

const password = () => randomBytes(24).toString('hex')
const databasePassword = password()
await writeFile(paths[0], `MYSQL_ROOT_PASSWORD=${password()}\nMYSQL_PASSWORD=${databasePassword}\n`, {
  mode: 0o600,
  flag: 'wx',
})
await writeFile(paths[1], `OFFERFLOW_DB_PASSWORD=${databasePassword}\nOFFERFLOW_DEMO_PASSWORD=${password()}\n`, {
  mode: 0o600,
  flag: 'wx',
})
console.log('Created private .env and .env.app files. No credentials were printed.')
console.log('Local demo usernames: demo-a and demo-b. Their password is in .env.app.')
