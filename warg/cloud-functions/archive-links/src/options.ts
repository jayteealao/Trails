/**
 * The function's settings. No minInstances and no CPU boost: an idle function
 * costs nothing, and the small bundle keeps its cold start short. Kept out of
 * index.ts, whose exports are only the deployed functions.
 */
export const ARCHIVE_LINKS_OPTIONS = { memory: '256MiB', maxInstances: 20, timeoutSeconds: 60 } as const;
