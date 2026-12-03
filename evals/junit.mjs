const invalid = (message) => { throw new Error(`Invalid Surefire XML: ${message}`) }
const xmlCharacter = (code) => code === 9 || code === 10 || code === 13
  || (code >= 0x20 && code <= 0xd7ff) || (code >= 0xe000 && code <= 0xfffd)
  || (code >= 0x10000 && code <= 0x10ffff)

function decode(text) {
  return text.replace(/&([^;]*);|&/g, (match, entity) => {
    const named = { amp: '&', lt: '<', gt: '>', quot: '"', apos: "'" }
    if (Object.hasOwn(named, entity)) return named[entity]
    if (/^#(?:[0-9]+|x[0-9a-fA-F]+)$/.test(entity)) {
      const code = entity.startsWith('#x') ? Number.parseInt(entity.slice(2), 16) : Number(entity.slice(1))
      if (xmlCharacter(code)) return String.fromCodePoint(code)
    }
    invalid(`unsupported entity ${match}`)
  })
}

// A bounded, non-expanding XML subset, not a general XML/DTD implementation.
function document(source) {
  if (Buffer.byteLength(source) > 8 * 1024 * 1024) invalid('report exceeds 8 MiB')
  for (const character of source) if (!xmlCharacter(character.codePointAt(0))) invalid('invalid XML character')
  const roots = []
  const stack = []
  let cursor = 0
  const text = (value) => {
    if (stack.length) stack.at(-1).text += value
    else if (value.trim()) invalid('text outside the root element')
  }
  while (cursor < source.length) {
    if (source[cursor] !== '<') {
      const end = source.indexOf('<', cursor)
      const value = source.slice(cursor, end < 0 ? source.length : end)
      if (value.includes(']]>')) invalid('unescaped CDATA terminator')
      text(decode(value))
      cursor = end < 0 ? source.length : end
    } else if (source.startsWith('<!--', cursor)) {
      const end = source.indexOf('-->', cursor + 4)
      if (end < 0 || source.slice(cursor + 4, end).includes('--')) invalid('malformed comment')
      cursor = end + 3
    } else if (source.startsWith('<![CDATA[', cursor)) {
      const end = source.indexOf(']]>', cursor + 9)
      if (end < 0 || !stack.length) invalid('malformed CDATA')
      text(source.slice(cursor + 9, end))
      cursor = end + 3
    } else if (source.startsWith('<?xml ', cursor) && cursor === 0) {
      const end = source.indexOf('?>', cursor)
      if (end < 0 || !/^<\?xml version=(?:"1\.0"|'1\.0')(?: encoding=(?:"UTF-8"|'UTF-8'))?(?: standalone=(?:"yes"|'yes'))?\?>$/i.test(source.slice(cursor, end + 2))) {
        invalid('unsupported XML declaration')
      }
      cursor = end + 2
    } else if (source.startsWith('</', cursor)) {
      const match = /^<\/([A-Za-z_][A-Za-z0-9_.:-]*)\s*>/.exec(source.slice(cursor))
      if (!match || stack.pop()?.name !== match[1]) invalid('mismatched closing element')
      cursor += match[0].length
    } else {
      const match = /^<([A-Za-z_][A-Za-z0-9_.:-]*)/.exec(source.slice(cursor))
      if (!match) invalid('unsupported declaration or malformed element')
      const node = { name: match[1], attributes: Object.create(null), children: [], text: '' }
      cursor += match[0].length
      let selfClosing = false
      while (true) {
        const whitespace = /^\s*/.exec(source.slice(cursor))[0]
        cursor += whitespace.length
        if (source.startsWith('/>', cursor)) { selfClosing = true; cursor += 2; break }
        if (source[cursor] === '>') { cursor += 1; break }
        const attribute = /^([A-Za-z_][A-Za-z0-9_.:-]*)\s*=\s*(?:"([^"<]*)"|'([^'<]*)')/.exec(source.slice(cursor))
        if (!whitespace || !attribute) invalid('malformed attribute')
        if (Object.hasOwn(node.attributes, attribute[1])) invalid('duplicate attribute')
        node.attributes[attribute[1]] = decode(attribute[2] ?? attribute[3])
        cursor += attribute[0].length
      }
      if (stack.length) stack.at(-1).children.push(node)
      else roots.push(node)
      if (!selfClosing) stack.push(node)
      if (stack.length > 16) invalid('excessive nesting')
    }
  }
  if (stack.length || roots.length !== 1) invalid('expected one complete root')
  return roots[0]
}

const onlyChildren = (node, names) => {
  if (node.text.trim() || node.children.some((child) => !names.includes(child.name))) {
    invalid(`unsupported content in ${node.name}`)
  }
}
const count = (value, name) => {
  if (!/^(0|[1-9][0-9]*)$/.test(value) || !Number.isSafeInteger(Number(value))) invalid(`invalid ${name} count`)
  return Number(value)
}
const nonempty = (value, name) => {
  if (typeof value !== 'string' || !value.trim()) invalid(`missing ${name}`)
  return value
}

export function parseSurefire(source, { className, runId }) {
  const suite = document(source)
  if (suite.name !== 'testsuite' || suite.attributes.name !== className) invalid('unexpected test suite')
  if (Object.hasOwn(suite.attributes, 'flakes') && count(suite.attributes.flakes, 'flakes') !== 0) {
    invalid('flaky/retried tests are not clean evidence')
  }
  onlyChildren(suite, ['properties', 'testcase', 'system-out', 'system-err'])
  for (const child of suite.children.filter((entry) => ['system-out', 'system-err'].includes(entry.name))) {
    if (child.children.length) invalid('nested suite output')
  }
  const properties = suite.children.filter((child) => child.name === 'properties')
  if (properties.length !== 1) invalid('expected one properties element')
  onlyChildren(properties[0], ['property'])
  const values = new Map()
  for (const property of properties[0].children) {
    onlyChildren(property, [])
    const name = nonempty(property.attributes.name, 'property name')
    if (values.has(name) || typeof property.attributes.value !== 'string') invalid('duplicate or invalid property')
    values.set(name, property.attributes.value)
  }
  if (!runId || values.get('offerflow.eval.runId') !== runId) invalid('missing or stale execution nonce')
  const seen = new Set()
  const tests = suite.children.filter((child) => child.name === 'testcase').map((test) => {
    onlyChildren(test, ['failure', 'error', 'skipped', 'system-out', 'system-err'])
    const classname = nonempty(test.attributes.classname, 'testcase classname')
    const name = nonempty(test.attributes.name, 'testcase name')
    if (classname !== className) invalid('unexpected testcase class')
    if (test.attributes.status && test.attributes.status !== 'run') invalid('unsupported testcase status')
    const selector = `${classname}#${name}`
    if (seen.has(selector)) invalid(`duplicate selector ${selector}`)
    seen.add(selector)
    const outcomes = test.children.filter((child) => ['failure', 'error', 'skipped'].includes(child.name))
    if (outcomes.length > 1) invalid(`ambiguous outcome for ${selector}`)
    for (const child of test.children) if (child.children.length) invalid('nested testcase output')
    return {
      classname, name,
      status: outcomes.length ? { failure: 'failed', error: 'error', skipped: 'skipped' }[outcomes[0].name] : 'passed',
      ...(outcomes.length ? { detail: outcomes[0].attributes.message ?? outcomes[0].text } : {}),
    }
  })
  for (const [attribute, status] of [['tests', null], ['failures', 'failed'], ['errors', 'error'], ['skipped', 'skipped']]) {
    const measured = status === null ? tests.length : tests.filter((test) => test.status === status).length
    if (count(suite.attributes[attribute], attribute) !== measured) invalid(`${attribute} summary disagrees with testcases`)
  }
  if (!tests.length) invalid('empty test suite')
  return { format: 'maven-surefire-xml', suite: className, tests }
}
