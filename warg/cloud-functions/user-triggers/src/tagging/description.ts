import { FieldPath, type Firestore } from 'firebase-admin/firestore';
import { TAGS_COLLECTION, readTagState } from '@warg/shared/tag-contract';
import { truncateText } from './questions.js';

/**
 * The hidden description of a tag in a reader's vocabulary: built once by
 * Gemini from the reader's own articles that carry the tag, and stored on the
 * vocabulary entry, where the tag's question reads it as its criterion.
 */

/** How many tag docs the source query reads before the code-side checks. */
const SOURCE_QUERY_LIMIT = 25;

/** The longest excerpt of one source article that is sent. */
const SOURCE_EXCERPT_CHARS = 600;

export interface DescriptionSource {
  itemId: string;
  title: string;
  url: string;
  excerpt: string;
}

function text(value: unknown): string {
  return typeof value === 'string' ? value : '';
}

/**
 * Up to `limit` of the reader's articles on which the tag is applied, with
 * their title, URL and a short excerpt. The collection-group query is bounded
 * to the reader's subtree by document id, and each hit is checked again in
 * code to be a tag doc under users/{uid}/articles/, so no other reader's
 * article is ever returned.
 */
export async function findDescriptionSources(
  db: Firestore,
  uid: string,
  name: string,
  limit: number
): Promise<DescriptionSource[]> {
  // Document paths sort segment by segment, so every doc under users/{uid}
  // sorts after `users/{uid}` and before `users/{uid}\u0000`, and no other
  // reader's doc (`users/{uid}x/...`) sorts between them.
  const snap = await db
    .collectionGroup(TAGS_COLLECTION)
    .where('tag', '==', name)
    .orderBy(FieldPath.documentId())
    .startAt(`users/${uid}`)
    .endBefore(`users/${uid}\u0000`)
    .limit(SOURCE_QUERY_LIMIT)
    .get();

  const articleRefs = [];
  for (const doc of snap.docs) {
    const article = doc.ref.parent.parent;
    const user = article?.parent.parent;
    if (!article || !user || article.parent.id !== 'articles' || user.id !== uid || user.parent.id !== 'users') continue;
    if (readTagState(doc.data()) !== 'applied') continue;
    articleRefs.push(article);
    if (articleRefs.length >= limit) break;
  }
  if (articleRefs.length === 0) return [];

  const articles = await db.getAll(...articleRefs);
  return articles.flatMap((article) => {
    const data = article.data();
    if (!data) return [];
    return [
      {
        itemId: article.id,
        title: text(data['title']),
        url: text(data['url']),
        excerpt: truncateText(text(data['excerpt']), SOURCE_EXCERPT_CHARS),
      },
    ];
  });
}
