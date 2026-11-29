import type { VocabularyState } from '@warg/shared/tag-contract';
import type { JevNoul, JevRequest } from './jev-client.js';

/**
 * All wording of the tagging questions lives in this file.
 *
 * The article is data: its title and text sit only in the state, under
 * `article`, and no instruction or criterion quotes them. Each question names
 * one tag of the reader's vocabulary, so an answer can only ever score a tag
 * that was asked about.
 */

/** One tag of a reader's vocabulary, as the run reads it. */
export interface VocabularyEntry {
  name: string;
  state: VocabularyState;
  /** The hidden description of the tag, when one was built. */
  description?: string;
}

export function tagInstructions(name: string): string {
  return `Does the tag "${name}" fit \`article\`?`;
}

/** What "yes" means: the tag's description, or, while it has none, that the article is mainly about the tag. */
export function tagTrueCriterion(entry: VocabularyEntry): string {
  const description = entry.description?.trim();
  return description ? description : `\`article\` is mainly about ${entry.name}.`;
}

export function tagFalseCriterion(name: string): string {
  return `\`article\` mentions ${name} only in passing, or is about something else.`;
}

export function tagQuestion(entry: VocabularyEntry): JevNoul {
  return {
    type: 'noul',
    instructions: tagInstructions(entry.name),
    criteria: { true: tagTrueCriterion(entry), false: tagFalseCriterion(entry.name) },
  };
}

/**
 * The request for one article: the state holds the article, and each entry
 * gets one question under the key `tag_<n>`. `keyToTag` maps each key back to
 * its entry; an answer under any other key has no tag.
 */
export function buildJevRequest(
  model: string,
  article: { title: string; text: string },
  entries: readonly VocabularyEntry[]
): { request: JevRequest; keyToTag: Map<string, VocabularyEntry> } {
  const questions: Record<string, JevNoul> = {};
  const keyToTag = new Map<string, VocabularyEntry>();
  entries.forEach((entry, index) => {
    const key = `tag_${index}`;
    questions[key] = tagQuestion(entry);
    keyToTag.set(key, entry);
  });
  return {
    request: { model, state: { article: { title: article.title, text: article.text } }, questions },
    keyToTag,
  };
}

/**
 * The text cut to at most `maxChars` characters, at the last whitespace before
 * the limit so no word is split. A text with no whitespace before the limit is
 * cut at the limit.
 */
export function truncateText(text: string, maxChars: number): string {
  if (text.length <= maxChars) return text;
  const head = text.slice(0, maxChars);
  if (/\s/.test(text.charAt(maxChars))) return head.trimEnd();
  const match = /\s\S*$/.exec(head);
  if (!match || match.index === 0) return head;
  return head.slice(0, match.index).trimEnd();
}
