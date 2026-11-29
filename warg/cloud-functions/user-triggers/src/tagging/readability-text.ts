import { Storage } from '@google-cloud/storage';

/**
 * Reads the readability text of an archive from GCS: the markdown object that
 * the archive pipeline stored at the `gcs_path` of the article's readability
 * entry. The object may be stored gzip-encoded; `download()` decompresses it
 * by default.
 */

/** The part of a storage client that the loader uses, so a test can pass its own. */
export interface TextStorage {
  bucket(name: string): { file(path: string): { download(): Promise<[Buffer]> } };
}

/** The storage could not give the text. Passing: a later run may read it. */
export class TextUnavailableError extends Error {
  constructor(message: string, options?: { cause?: unknown }) {
    super(message, options);
    this.name = 'TextUnavailableError';
  }
}

/** `gs://<bucket>/<path>` split into its bucket and object path, or undefined for any other string. */
export function parseGcsPath(gcsPath: string): { bucket: string; path: string } | undefined {
  const match = /^gs:\/\/([^/]+)\/(.+)$/.exec(gcsPath);
  if (!match || !match[1] || !match[2]) return undefined;
  return { bucket: match[1], path: match[2] };
}

/** The UTF-8 text of the object at `gcsPath`. Throws `TextUnavailableError` when it cannot be read. */
export async function loadReadabilityText(gcsPath: string, storage: TextStorage = new Storage()): Promise<string> {
  const location = parseGcsPath(gcsPath);
  if (!location) throw new TextUnavailableError('the readability path is not a gs:// path');
  try {
    const [bytes] = await storage.bucket(location.bucket).file(location.path).download();
    return bytes.toString('utf8');
  } catch (error) {
    const detail = error instanceof Error ? error.message : String(error);
    throw new TextUnavailableError(`could not read the readability text: ${detail}`, { cause: error });
  }
}
