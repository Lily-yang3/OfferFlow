import { constants } from 'node:fs'
import { open, realpath, stat } from 'node:fs/promises'
import { join, resolve } from 'node:path'
import { ContractError, location, sha256 } from './contracts.mjs'

export const IMAGE_LIMITS = Object.freeze({ file_bytes: 8 * 1024 * 1024, batch_bytes: 32 * 1024 * 1024, pixels: 16777216 })
const bindings = new WeakMap()
const check = (condition, reason) => {
  if (!condition) throw new ContractError(location('<quality>', 1, 'images'), reason)
}
const dimensions = (width, height) => {
  check(width > 0 && height > 0 && width * height <= IMAGE_LIMITS.pixels, 'unknown or oversized image dimensions')
  return { width, height }
}

function identifyImage(bytes) {
  if (bytes.length >= 45 && bytes.subarray(0, 8).equals(Buffer.from('89504e470d0a1a0a', 'hex'))) {
    let offset = 8, header = null, data = false
    while (offset + 12 <= bytes.length) {
      const length = bytes.readUInt32BE(offset), end = offset + length + 12
      check(end <= bytes.length, 'truncated PNG chunk')
      const type = bytes.toString('ascii', offset + 4, offset + 8)
      if (offset === 8) {
        check(type === 'IHDR' && length === 13, 'missing PNG header')
        header = dimensions(bytes.readUInt32BE(offset + 8), bytes.readUInt32BE(offset + 12))
      } else check(type !== 'IHDR', 'duplicate PNG header')
      if (type === 'IDAT' && length > 0) data = true
      if (type === 'IEND') {
        check(length === 0 && end === bytes.length && data, 'incomplete PNG envelope')
        return { media_type: 'image/png', ...header }
      }
      offset = end
    }
    check(false, 'incomplete PNG envelope')
  }
  if (bytes.length >= 16 && bytes.readUInt16BE(0) === 0xffd8 && bytes.readUInt16BE(bytes.length - 2) === 0xffd9) {
    let offset = 2, frame = null
    while (offset + 4 < bytes.length) {
      check(bytes[offset++] === 0xff, 'invalid JPEG marker')
      while (offset < bytes.length && bytes[offset] === 0xff) offset++
      check(offset + 3 <= bytes.length - 2, 'truncated JPEG marker')
      const marker = bytes[offset++], length = bytes.readUInt16BE(offset)
      check(length >= 2 && offset + length <= bytes.length - 2, 'truncated JPEG segment')
      if (marker >= 0xc0 && marker <= 0xcf && ![0xc4, 0xc8, 0xcc].includes(marker)) {
        check(length >= 8 && bytes[offset + 7] > 0 && length === 8 + 3 * bytes[offset + 7], 'invalid JPEG frame')
        frame = dimensions(bytes.readUInt16BE(offset + 5), bytes.readUInt16BE(offset + 3))
      }
      if (marker === 0xda) {
        check(frame !== null && offset + length < bytes.length - 2, 'missing JPEG frame or scan')
        return { media_type: 'image/jpeg', ...frame }
      }
      check(marker !== 0xd8 && marker !== 0xd9 && marker !== 0 && marker !== 1
        && !(marker >= 0xd0 && marker <= 0xd7), 'unexpected JPEG marker before scan')
      offset += length
    }
  }
  check(false, 'expected a binary PNG/JPEG envelope, not text or a placeholder')
}

function seal(records) {
  const handle = Object.freeze({})
  bindings.set(handle, records.map(record => Object.freeze({ ...record })))
  return handle
}

// An opaque, privately stored snapshot prevents metadata-only "verified image" claims.
export function bindQualityImages(images) {
  check(Array.isArray(images) && images.length <= 160, 'too many image inputs')
  const records = [], seen = new Set()
  let total = 0
  for (const image of images) {
    check(image instanceof Uint8Array && image.byteLength <= IMAGE_LIMITS.file_bytes, 'invalid or oversized binary image')
    total += image.byteLength
    check(total <= IMAGE_LIMITS.batch_bytes, 'image batch exceeds 32 MiB')
    const bytes = Buffer.from(image), digest = sha256(bytes), format = identifyImage(bytes)
    check(!seen.has(digest), 'duplicate image bytes; bind shared material only once')
    seen.add(digest)
    records.push({ sha256: digest, bytes: bytes.length, ...format, file: null, check: 'binary_envelope_and_sha256_not_decoder' })
  }
  return seal(records)
}

export function boundQualityImages(handle) {
  if (handle === undefined) return []
  check(bindings.has(handle), 'expected an original binary image binding, not caller-edited metadata')
  return bindings.get(handle).map(record => ({ ...record }))
}

export async function loadQualityImages(images, directory) {
  if (directory === undefined) return undefined
  const root = resolve(directory)
  check(await realpath(root) === root && (await stat(root)).isDirectory(), 'image root must be a real directory, not a symlink')
  const records = [], seen = new Set()
  let total = 0
  for (const image of images) {
    if (image.sha256 === null || seen.has(image.sha256)) continue
    check(/^[a-f0-9]{64}$/.test(image.sha256) && ['image/png', 'image/jpeg'].includes(image.media_type), 'invalid image identity')
    seen.add(image.sha256)
    const path = join(root, `${image.sha256}.${image.media_type === 'image/png' ? 'png' : 'jpg'}`)
    let handle
    try { handle = await open(path, constants.O_RDONLY | constants.O_NONBLOCK | constants.O_NOFOLLOW) }
    catch (error) { if (error.code === 'ENOENT') continue; throw error }
    try {
      const information = await handle.stat()
      check(information.isFile() && information.size <= IMAGE_LIMITS.file_bytes, 'expected a bounded regular image file')
      check(total + information.size <= IMAGE_LIMITS.batch_bytes, 'image batch exceeds 32 MiB')
      const bytes = Buffer.alloc(Math.min(IMAGE_LIMITS.file_bytes, IMAGE_LIMITS.batch_bytes - total) + 1)
      let length = 0
      while (length < bytes.length) {
        const read = await handle.read(bytes, length, bytes.length - length, length)
        if (read.bytesRead === 0) break
        length += read.bytesRead
      }
      check(length < bytes.length, 'image file or batch grew beyond its bound')
      const content = bytes.subarray(0, length), format = identifyImage(content)
      check(sha256(content) === image.sha256 && format.media_type === image.media_type, 'image bytes/type do not match the manifest')
      total += length
      records.push({ sha256: image.sha256, bytes: length, ...format, file: path, check: 'binary_envelope_and_sha256_not_decoder' })
    } finally { await handle.close() }
  }
  return seal(records)
}
