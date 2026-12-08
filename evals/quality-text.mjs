import { ContractError, location } from './contracts.mjs'

export const LONG_TRANSCRIPT_LIMITS = Object.freeze({
  utf16_units: 131072,
  normalized_code_points: 32768,
  batch_alignment_word_work: 536870912,
})
const requireText = (condition, reason) => {
  if (!condition) throw new ContractError(location('<quality>', 1, 'transcript'), reason)
}

export function normalizeLongTranscript(value) {
  requireText(typeof value === 'string' && value.isWellFormed() && value.length <= LONG_TRANSCRIPT_LIMITS.utf16_units,
    `expected well-formed Unicode text of at most ${LONG_TRANSCRIPT_LIMITS.utf16_units} UTF-16 units`)
  const normalized = value.normalize('NFC').replace(/\p{White_Space}/gu, '')
  requireText([...normalized].length <= LONG_TRANSCRIPT_LIMITS.normalized_code_points,
    `normalized text exceeds ${LONG_TRANSCRIPT_LIMITS.normalized_code_points} Unicode code points`)
  return normalized
}

export function alignmentBounds(referenceLength, hypothesisLength) {
  const pattern = Math.min(referenceLength, hypothesisLength), text = Math.max(referenceLength, hypothesisLength)
  const words = pattern ? Math.ceil((pattern + 1) / 64) : 0, blocks = Math.floor(pattern / 64), remainder = pattern % 64
  return {
    alignment_word_work: words * (pattern + text),
    mask_payload_upper_bytes: 8 * (64 * blocks * (blocks + 1) / 2 + remainder * (blocks + 1)),
  }
}

export function longCharacterErrors(reference, hypothesis) {
  const expected = [...normalizeLongTranscript(reference)], actual = [...normalizeLongTranscript(hypothesis)]
  const [pattern, text] = expected.length <= actual.length ? [expected, actual] : [actual, expected]
  const size = pattern.length, bounds = alignmentBounds(expected.length, actual.length)
  let distance = text.length
  if (size > 0) {
    const masks = new Map(), limit = (1n << BigInt(size)) - 1n, high = 1n << BigInt(size - 1)
    let bit = 1n
    for (const point of pattern) {
      masks.set(point, (masks.get(point) ?? 0n) | bit)
      bit <<= 1n
    }
    let positive = limit, negative = 0n
    distance = size
    // Myers' global unit-cost recurrence. All state is masked to the pattern width;
    // no windows, approximation, edit cutoff, or per-chunk alignment is involved.
    for (const point of text) {
      const equal = masks.get(point) ?? 0n, vertical = equal | negative
      const horizontal = ((((equal & positive) + positive) ^ positive) | equal) & limit
      let plus = (negative | ~(horizontal | positive)) & limit
      let minus = positive & horizontal
      if (plus & high) distance++
      if (minus & high) distance--
      plus = ((plus << 1n) | 1n) & limit
      minus = (minus << 1n) & limit
      positive = (minus | ~(vertical | plus)) & limit
      negative = plus & vertical
    }
  }
  return { errors: distance, reference_characters: expected.length, hypothesis_characters: actual.length,
    empty_hypothesis: actual.length === 0, algorithm: 'global_unicode_myers_bigint', ...bounds }
}
