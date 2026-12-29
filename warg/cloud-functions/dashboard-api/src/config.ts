import type { Response } from 'express';
import { defineString } from 'firebase-functions/params';
import { requireConfig } from '@warg/signed-links/config';

// The archive bucket params (GCS_BUCKET, GCS_PROJECT_ID) are declared once in
// @warg/signed-links/config, shared with the archive-links function.
export { gcsBucket, gcsProjectId, requireConfig } from '@warg/signed-links/config';

/** The single dashboard user. Deploy configuration with no committed default. */
const DASHBOARD_USER_ID = defineString('DASHBOARD_USER_ID', {
  description: 'Firebase uid whose articles the dashboard reads. Required; there is no default.',
});

/** The dashboard user id, or an error that names DASHBOARD_USER_ID when it is not configured. */
export function getDashboardUserId(): string {
  return requireConfig(DASHBOARD_USER_ID);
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
