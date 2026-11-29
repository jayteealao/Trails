// Fixture: the tag contract names, as the drift check reads them.
export const TAGS_COLLECTION = 'tags';
export const TAG_VOCABULARY_COLLECTION = 'tagVocabulary';
export const TAGGING_COLLECTION = 'tagging';
export const TAGGING_STATUS_DOC = 'status';
export const TAG_STATES = ['applied', 'suggested', 'removed'] as const;
export const VOCABULARY_STATES = ['approved', 'pending'] as const;
export const TAG_ORIGINS = ['manual', 'auto', 'gemini'] as const;
export const TAGGING_STATUSES = ['tagged', 'failed', 'skipped'] as const;

export interface ArticleTagDoc {
  itemId: string;
  tag: string;
  state: string;
  origin: string;
  probability?: number;
  updatedAt: number;
}

export interface TagVocabularyDoc {
  name: string;
  state: string;
  description?: string;
  origin: string;
  createdAt: number;
  updatedAt: number;
}

export interface TaggingStatusDoc {
  status: string;
  reason?: string;
  at: number;
}
