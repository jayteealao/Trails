import { defineSecret, defineString } from 'firebase-functions/params';
import { hasValidInternalApiKey } from './auth.js';

/**
 * Every key this module holds is a Secret Manager secret, and the backfill
 * user and the gateway URL are deploy configuration with no committed default. Read each value only
 * inside a run or a request, never at module load: the platform binds secrets
 * to the environment at run time.
 */
export const PUBLIC_API_KEY = defineSecret('PUBLIC_API_KEY');
/** The dashboard's own key for the backfill status endpoint: the only key it accepts once the rotation ends. */
export const BACKFILL_STATUS_KEY = defineSecret('BACKFILL_STATUS_KEY');
export const CF_ACCESS_CLIENT_ID = defineSecret('CF_ACCESS_CLIENT_ID');
export const CF_ACCESS_CLIENT_SECRET = defineSecret('CF_ACCESS_CLIENT_SECRET');
export const BACKFILL_USER_ID = defineString('BACKFILL_USER_ID', {
  description: 'Firebase uid whose saved articles the backfill archives. Required; there is no default.',
});
export const GATEWAY_URL = defineString('GATEWAY_URL', {
  description: 'Base URL of the gateway worker that archives the backfilled articles. Required; there is no default.',
});

/** Returns the secret's value, or throws an error that names the secret when it is empty. */
export function requireSecret(param: { name: string; value(): string }): string {
  const value = param.value();
  if (!value) {
    throw new Error(`${param.name} is not configured; create it as a Secret Manager secret`);
  }
  return value;
}

/** Returns the deploy configuration value, or throws an error that names the param when it is empty. */
export function requireConfig(param: { name: string; value(): string }): string {
  const value = param.value();
  if (!value) {
    throw new Error(`${param.name} is not configured; set it in the function's deploy configuration`);
  }
  return value;
}

/** The backfill user id, or an error that names BACKFILL_USER_ID when it is not configured. */
export function getBackfillUserId(): string {
  return requireConfig(BACKFILL_USER_ID);
}

/** The gateway URL, or an error that names GATEWAY_URL when it is not configured. */
export function getGatewayUrl(): string {
  return requireConfig(GATEWAY_URL);
}

/**
 * The key-rotation switch, from the function's deploy configuration. Only the
 * exact value `true` turns it on; anything else, unset included, is off. Read
 * per call: the same value decides at deploy time whether the old key is bound
 * and at run time whether it is accepted.
 */
export function dualAcceptOn(): boolean {
  return process.env['KEY_ROTATION_DUAL_ACCEPT'] === 'true';
}

let oldKey: ReturnType<typeof defineSecret> | undefined;

/**
 * The old shared internal key, or undefined while the key-rotation switch is
 * off. The status endpoint declares, binds and accepts it only while the
 * switch is on, so the dashboard keeps working while it moves to its own key.
 * With the switch off the module does not declare it at all: firebase-tools
 * checks every declared secret at deploy, and the old key's destroyed versions
 * would block the deploy. Declared once per process, on first use with the
 * switch on.
 */
export function oldInternalKey(): ReturnType<typeof defineSecret> | undefined {
  if (!dualAcceptOn()) return undefined;
  oldKey ??= defineSecret('INTERNAL_API_KEY');
  return oldKey;
}

/** The secrets the status endpoint binds; the old shared key only while the rotation switch is on. */
export function statusSecrets() {
  const old = oldInternalKey();
  return [BACKFILL_STATUS_KEY, ...(old ? [old] : [])];
}

/**
 * Constant-time check of a provided key against the status endpoint's own key
 * and, while the rotation switch is on, the old shared key. Both comparisons
 * run before they are combined, so the time taken does not depend on which
 * key matched. Values are read at call time.
 */
export function statusKeyMatches(provided: string | null | undefined): boolean {
  const ownMatch = hasValidInternalApiKey(provided, BACKFILL_STATUS_KEY.value());
  const old = oldInternalKey();
  const oldMatch = old !== undefined && hasValidInternalApiKey(provided, old.value());
  return ownMatch || oldMatch;
}

/** The gateway /begin client configuration, read at call time. Throws before any network call when the public key is empty. */
export function gatewayBeginConfig(gatewayUrl: string) {
  return {
    gatewayUrl,
    publicApiKey: requireSecret(PUBLIC_API_KEY),
    cfAccessClientId: CF_ACCESS_CLIENT_ID.value(),
    cfAccessClientSecret: CF_ACCESS_CLIENT_SECRET.value(),
  };
}
