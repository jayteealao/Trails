import { defineString } from 'firebase-functions/params';

/**
 * Deploy configuration of this function. Each value is a Firebase param with
 * no default: a non-interactive deploy without a value fails and names it.
 * Read a value only inside a request, through its getter, never at module
 * load: deploy discovery loads this module, and tests stage values after import.
 */

export const GATEWAY_URL = defineString('GATEWAY_URL', {
  description: 'Base URL of the gateway worker that receives the event log. Required; there is no default.',
});
export const GCS_BUCKET = defineString('GCS_BUCKET', {
  description: 'Cloud Storage bucket that holds the archives. Required; there is no default.',
});
export const GCS_PROJECT_ID = defineString('GCS_PROJECT_ID', {
  description: 'Google Cloud project of the archive bucket. Required; there is no default.',
});

/** Returns the param's value, or throws an error that names the param when it is empty. */
export function requireConfig(param: { name: string; value(): string }): string {
  const value = param.value();
  if (!value) {
    throw new Error(`${param.name} is not configured; set it in the function's deploy configuration`);
  }
  return value;
}

export function gatewayUrl(): string {
  return requireConfig(GATEWAY_URL);
}

export function gcsBucket(): string {
  return requireConfig(GCS_BUCKET);
}

export function gcsProjectId(): string {
  return requireConfig(GCS_PROJECT_ID);
}
