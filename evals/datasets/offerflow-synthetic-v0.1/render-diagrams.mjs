import { spawnSync } from 'node:child_process'
import { chmod, mkdir, readFile, writeFile } from 'node:fs/promises'
import { dirname, join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

const root = dirname(fileURLToPath(import.meta.url))
const escape = text => String(text).replace(/[&<>"']/g, value =>
  ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&apos;' })[value])
const anchor = (node, side) => {
  const { x, y, w, h } = node
  const result = { top: [x + w / 2, y], right: [x + w, y + h / 2],
    bottom: [x + w / 2, y + h], left: [x, y + h / 2] }[side]
  if (!result) throw new Error(`Unknown port: ${side}`)
  return result
}

export function renderSvg(diagram, width = 1400, height = 900) {
  if (width !== 1400 || height !== 900 || diagram.nodes.length > 16 || diagram.edges.length > 24) throw new Error('Unsupported diagram bounds')
  for (const node of diagram.nodes) {
    if (![node.x, node.y, node.w, node.h].every(Number.isFinite)) throw new Error('Invalid node coordinates')
  }
  for (const edge of diagram.edges) {
    if (![edge.label_x, edge.label_y, ...edge.via.flat()].every(Number.isFinite)
      || edge.via.some(point => point.length !== 2)) throw new Error('Invalid edge coordinates')
  }
  for (const zone of diagram.zones ?? []) {
    if (![zone.x, zone.y, zone.w, zone.h].every(Number.isFinite)) throw new Error('Invalid zone coordinates')
  }
  const nodes = new Map(diagram.nodes.map(node => [node.id, node]))
  const lines = [
    `<svg xmlns="http://www.w3.org/2000/svg" width="${width}" height="${height}" viewBox="0 0 ${width} ${height}">`,
    `<rect width="${width}" height="${height}" fill="#f7faf8"/>`,
    '<g font-family="PingFang SC,Helvetica,Arial,sans-serif" fill="#19382e">',
    `<text x="40" y="52" font-size="30" font-weight="600">${escape(diagram.title)}</text>`,
    `<text id="caption" x="40" y="88" font-size="18" fill="#4a6259">${escape(diagram.subtitle)}</text>`,
  ]
  for (const zone of diagram.zones ?? []) {
    lines.push(`<rect x="${zone.x}" y="${zone.y}" width="${zone.w}" height="${zone.h}" rx="16" fill="#eaf3ed" stroke="#8daf9e" stroke-dasharray="8 6"/>`,
      `<text x="${zone.x + 18}" y="${zone.y + 28}" font-size="18" fill="#416652">${escape(zone.label)}</text>`)
  }
  if (diagram.timeline) {
    const axis = diagram.timeline
    for (let hour = 0; hour <= axis.hours; hour++) {
      const x = axis.x + hour * axis.pixels_per_hour
      lines.push(`<line x1="${x}" x2="${x}" y1="${axis.y + 15}" y2="760" stroke="#d4e4da" stroke-dasharray="5 6"/>`,
        `<text x="${x}" y="${axis.y}" font-size="20" text-anchor="middle">${axis.start_hour + hour}:00</text>`)
    }
  }
  for (const edge of diagram.edges) {
    if (!nodes.has(edge.from) || !nodes.has(edge.to)) throw new Error(`Unknown endpoint: ${edge.id}`)
    const points = [anchor(nodes.get(edge.from), edge.from_port), ...edge.via, anchor(nodes.get(edge.to), edge.to_port)]
    const [x, y] = points.at(-1), [px, py] = points.at(-2), length = Math.hypot(x - px, y - py)
    if (length < 16) throw new Error(`Arrow endpoint too short: ${edge.id}`)
    const dx = (x - px) / length, dy = (y - py) / length
    const triangle = [[x, y], [x - 14 * dx + 6 * dy, y - 14 * dy - 6 * dx], [x - 14 * dx - 6 * dy, y - 14 * dy + 6 * dx]]
    const color = edge.danger ? '#a94a39' : '#28725b'
    // ImageIO's SVG reader omits markers and paint-order; use explicit geometry.
    lines.push(`<polyline id="${edge.id}" points="${points.map(point => point.join(',')).join(' ')}" fill="none" stroke="${color}" stroke-width="3" stroke-linejoin="round"/>`,
      `<polygon points="${triangle.map(point => point.join(',')).join(' ')}" fill="${color}"/>`)
  }
  for (const edge of diagram.edges) {
    const label = `${edge.id} ${edge.label}`
    const labelWidth = [...label].reduce((sum, character) => sum + (character.codePointAt(0) > 127 ? 20 : 11), 16)
    lines.push(`<rect x="${edge.label_x - labelWidth / 2}" y="${edge.label_y - 22}" width="${labelWidth}" height="28" rx="4" fill="#f7faf8"/>`,
      `<text x="${edge.label_x}" y="${edge.label_y}" text-anchor="middle" font-size="18" font-weight="600" fill="${edge.danger ? '#913e30' : '#225d48'}">${escape(label)}</text>`)
  }
  for (const node of diagram.nodes) {
    lines.push(`<g id="${node.id}"><rect x="${node.x}" y="${node.y}" width="${node.w}" height="${node.h}" rx="10" fill="#ffffff" stroke="#37775d" stroke-width="2"/>`)
    node.lines.forEach((text, index) => {
      const y = node.y + node.h / 2 - (node.lines.length - 1) * 15 + 8 + index * 30
      lines.push(`<text x="${node.x + node.w / 2}" y="${y}" text-anchor="middle" font-size="${index ? 19 : 23}" font-weight="${index ? 400 : 600}">${escape(text)}</text>`)
    })
    lines.push('</g>')
  }
  lines.push('<text x="40" y="880" font-size="15" fill="#5b6d64">AI原创虚构图 · 未经独立人工标注 · 仅作合成题设，不是系统运行证据</text>', '</g></svg>\n')
  return lines.join('\n')
}

async function main(args) {
  if (args.length !== 2 || args[0] !== '--out') throw new Error('Usage: node render-diagrams.mjs --out NEW_DIRECTORY')
  if (process.platform !== 'darwin') throw new Error('PNG rendering uses installed macOS sips; no downloader is provided')
  const directory = resolve(args[1])
  const source = JSON.parse(await readFile(join(root, 'control/diagrams.json'), 'utf8'))
  await mkdir(directory, { mode: 0o700 })
  await mkdir(join(directory, 'svg'), { mode: 0o700 })
  await mkdir(join(directory, 'png'), { mode: 0o700 })
  const records = []
  for (const diagram of source.diagrams) {
    if (!/^OF0(?:1[3-9]|20)$/.test(diagram.scene)) throw new Error('Unexpected image scene')
    const svg = join(directory, 'svg', `${diagram.scene}.svg`)
    const png = join(directory, 'png', `${diagram.scene}.png`)
    await writeFile(svg, renderSvg(diagram, source.width, source.height), { flag: 'wx', mode: 0o600 })
    const result = spawnSync('/usr/bin/sips', ['--setProperty', 'format', 'png', svg, '--out', png],
      { encoding: 'utf8', timeout: 20000, maxBuffer: 1024 * 1024 })
    const record = { scene: diagram.scene, command: '/usr/bin/sips', args: ['--setProperty', 'format', 'png', svg, '--out', png],
      status: result.status, signal: result.signal, error: result.error?.message ?? null, stdout: result.stdout, stderr: result.stderr }
    records.push(record)
    if (result.error || result.status !== 0) {
      await writeFile(join(directory, 'render-log.json'), JSON.stringify(records, null, 2) + '\n', { flag: 'wx', mode: 0o600 })
      throw new Error(`Rendering ${diagram.scene} failed; see ${join(directory, 'render-log.json')}`)
    }
    await chmod(png, 0o600)
  }
  await writeFile(join(directory, 'render-log.json'), JSON.stringify(records, null, 2) + '\n', { flag: 'wx', mode: 0o600 })
  console.log(JSON.stringify({ rendered: records.length, directory }))
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  main(process.argv.slice(2)).catch(error => { console.error(error.message); process.exitCode = 1 })
}
