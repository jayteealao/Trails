/** The fields of a Readability extraction that its markdown carries. */
export interface ReadabilityMarkdownInput {
  title: string | null;
  byline: string | null;
  publishedTime: string | null;
  textContent: string | null;
}

/**
 * The markdown of a Readability extraction: the title as a heading, the byline,
 * the published time, then the plain text. This is the `readability` archive
 * that the app's reader and the tagger read; the readability worker writes it,
 * and the derive script writes it for pages archived without one.
 */
export function toMarkdown(result: ReadabilityMarkdownInput): string {
  const lines: string[] = [];

  if (result.title) {
    lines.push(`# ${result.title}`);
    lines.push('');
  }

  if (result.byline) {
    lines.push(`*${result.byline}*`);
    lines.push('');
  }

  if (result.publishedTime) {
    lines.push(`Published: ${result.publishedTime}`);
    lines.push('');
  }

  if (result.textContent) {
    lines.push(result.textContent.trim());
  }

  return lines.join('\n');
}
