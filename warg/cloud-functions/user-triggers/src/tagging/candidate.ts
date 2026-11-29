/**
 * The guard on a tag name that a model proposed. A name is normalised, then
 * rejected (never repaired) when it could break a tag list or a doc id, so a
 * bad proposal writes nothing.
 */

export type NameReject = 'empty' | 'comma' | 'too_long' | 'invalid_char';

/** NFKC, lowercase, trimmed, inner whitespace collapsed to one space. */
function normalForm(raw: string): string {
  return raw.normalize('NFKC').toLowerCase().trim().replace(/\s+/g, ' ');
}

/**
 * The normalised name, or why it is refused: empty; a comma (the app joins
 * tag names with commas); a slash, a control character, `.`, `..` or a
 * `__…__` name (none can be a Firestore doc id); or more than `maxChars`
 * characters after normalising.
 */
export function normaliseTagName(raw: string, maxChars: number): { name: string } | { reject: NameReject } {
  const name = normalForm(raw);
  if (name === '') return { reject: 'empty' };
  // Checked before the whitespace collapse, so a tab or a newline inside the name is refused too.
  const hasControl = /\p{Cc}/u.test(raw.normalize('NFKC').trim());
  if (name.includes(',')) return { reject: 'comma' };
  if (hasControl || name.includes('/') || name === '.' || name === '..' || /^__.*__$/.test(name)) {
    return { reject: 'invalid_char' };
  }
  if ([...name].length > maxChars) return { reject: 'too_long' };
  return { name };
}

/** Whether `name` equals one of `names` once both are NFKC-normalised and lowercased. */
export function isDuplicateName(name: string, names: readonly string[]): boolean {
  const key = normalForm(name);
  return names.some((existing) => normalForm(existing) === key);
}
