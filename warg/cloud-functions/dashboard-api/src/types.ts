import type { Pocket } from '@warg/article-writer';
import type { TaggingStatus } from '@warg/shared/tag-contract';

/**
 * Archive classification for dashboard display.
 */
export type ArchiveClassification =
  | 'unarchived'
  | 'incomplete'
  | 'complete'
  | 'failed'
  | 'processing';

/**
 * The 4 core archives required for "complete" classification.
 */
export const CORE_ARCHIVES = ['rendered', 'readability', 'markdown', 'singlefile'] as const;

/**
 * All archive keys that can exist on a canonical article.
 */
export const ALL_ARCHIVE_KEYS = [
  'rendered',
  'singlefile',
  'readability',
  'markdown',
  'monolith',
  'pdf',
  'screenshot',
  'ai_markdown',
] as const;

/**
 * Per-archive status for a single archive key.
 */
export interface ArchiveStatus {
  key: string;
  status: 'success' | 'pending' | 'failed' | 'absent';
  gcs_path?: string;
  compressed_size?: number;
  created_at?: string;
}

export interface ArticleHealth {
  completenessScore: number;
  missingCore: string[];
  failedArchives: string[];
  bestAvailableArchive: 'markdown' | 'readability' | 'singlefile' | 'rendered' | null;
  recommendedAction: 'retry_missing' | 'none';
}

/**
 * Article list item returned by GET /articles.
 */
export interface ArticleListItem {
  item_id: string;
  url: string;
  title?: string;
  domain: string;
  created_at: string;
  archive_classification: ArchiveClassification;
  archives: ArchiveStatus[];
  health: ArticleHealth;
  warg_request_id?: string;
  has_canonical: boolean;
}

/**
 * Full article detail returned by GET /articles/:itemId.
 */
export interface ArticleDetail extends ArticleListItem {
  metadata?: {
    byline?: string;
    excerpt?: string;
    published_time?: string | null;
    site_name?: string | null;
    title?: string;
    word_count?: number;
  };
  pocket?: Partial<Pocket>;
  images?: Array<{ src: string; height?: number; width?: number }>;
  firestore_status?: string;
  error?: string;
  processing_started_at?: string;
}

/**
 * Paginated response for article listing.
 */
export interface ArticleListResponse {
  articles: ArticleListItem[];
  total: number;
  page: number;
  limit: number;
  hasMore: boolean;
  /** Cursor for the next page of the unfiltered list; null on the last page and for a filtered list. */
  nextCursor: string | null;
}

/**
 * Response of GET /stats/completed-today: the articles that became complete
 * since `since`, the start of the current UTC day (ISO). An article becomes
 * complete when its last core archive succeeds, so an article whose core
 * archive is run again today counts again.
 *
 * The count covers the dashboard user's most recently added articles only (the
 * cap of the filtered list); `truncated` is true when the user has more, so an
 * older article that completed today may be missing from the count.
 */
export interface CompletedTodayResponse {
  completedToday: number;
  since: string;
  truncated: boolean;
}

/**
 * Response of GET /stats/tagging: the outcomes of the dashboard user's tagging
 * runs since `since` (ISO, `windowHours` before now). Each article keeps one
 * status doc, the outcome of its latest run, so an article counts once. Reasons
 * come from `failed` statuses only; a status without a reason counts as
 * `unknown`. Reasons never carry a tag name.
 */
export interface TaggingStatsResponse {
  since: string;
  windowHours: number;
  /** Every status, zeros included. */
  counts: Record<TaggingStatus, number>;
  /** By count, then by reason; at most TOP_FAILURE_REASONS entries. */
  topFailureReasons: Array<{ reason: string; count: number }>;
}
