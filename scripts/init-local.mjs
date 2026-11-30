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
const databaseUrl = 'jdbc:mysql://127.0.0.1:33077/offerflow?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&sslMode=DISABLED&allowPublicKeyRetrieval=true'
await writeFile(paths[0], `MYSQL_ROOT_PASSWORD=${password()}\nMYSQL_PASSWORD=${databasePassword}\nOFFERFLOW_DB_PORT=33077\nOFFERFLOW_API_PORT=8087\nOFFERFLOW_WEB_PORT=4187\n`, {
  mode: 0o600,
  flag: 'wx',
})
await writeFile(paths[1], `OFFERFLOW_DB_PASSWORD=${databasePassword}\nOFFERFLOW_DEMO_PASSWORD=${password()}\nOFFERFLOW_DB_URL=${databaseUrl}\nOFFERFLOW_TEST_DB_URL=${databaseUrl.replace('/offerflow?', '/offerflow_test?')}\n`, {
  mode: 0o600,
  flag: 'wx',
})
console.log('Created private .env and .env.app files. No credentials were printed.')
console.log('Local demo usernames: demo-a and demo-b. Their password is in .env.app.')
