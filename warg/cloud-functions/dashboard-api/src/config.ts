import type { Response } from 'express';
import { defineString } from 'firebase-functions/params';

/** The single dashboard user. Deploy configuration with no committed default. */
const DASHBOARD_USER_ID = defineString('DASHBOARD_USER_ID', {
  description: 'Firebase uid whose articles the dashboard reads. Required; there is no default.',
});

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

/** The dashboard user id, or an error that names DASHBOARD_USER_ID when it is not configured. */
export function getDashboardUserId(): string {
  return requireConfig(DASHBOARD_USER_ID);
}

export function gcsBucket(): string {
  return requireConfig(GCS_BUCKET);
}

export function gcsProjectId(): string {
  return requireConfig(GCS_PROJECT_ID);
}

/**
 * Resolves the dashboard user once per API-key request. When the deploy
 * configuration has no DASHBOARD_USER_ID it answers 500 and returns false;
 * there is no fallback user.
 */
export function dashboardUserConfigured(res: Response): boolean {
  try {
    getDashboardUserId();
    return true;
  } catch {
    console.error('[dashboard-api] DASHBOARD_USER_ID is not configured');
    res.status(500).json({ error: 'Server misconfigured' });
    return false;
  }
}
