import { defineString } from 'firebase-functions/params';

/** The archive bucket. Deploy configuration with no committed default. */
const GCS_BUCKET = defineString('GCS_BUCKET', {
  description: 'Cloud Storage bucket that holds the archives. Required; there is no default.',
});

/** The Google Cloud project of the archive bucket. Deploy configuration with no committed default. */
const GCS_PROJECT_ID = defineString('GCS_PROJECT_ID', {
  description: 'Google Cloud project of the archive bucket. Required; there is no default.',
});

/**
 * Returns the param's value, or throws an error that names the param when it
 * is empty. Read inside a request only, never at module load.
 */
export function requireConfig(param: { name: string; value(): string }): string {
  const value = param.value();
  if (!value) {
    throw new Error(`${param.name} is not configured; set it in the function's deploy configuration`);
  }
  return value;
}

export function gcsBucket(): string {
  return requireConfig(GCS_BUCKET);
}

export function gcsProjectId(): string {
  return requireConfig(GCS_PROJECT_ID);
}
