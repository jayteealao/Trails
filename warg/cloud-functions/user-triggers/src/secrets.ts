import { defineSecret, defineString } from 'firebase-functions/params';

/**
 * Every key this function holds is a Secret Manager secret, and the gateway URL
 * is deploy configuration with no committed default. Read a value only inside a
 * trigger run (through `.value()` or the helpers below), never at module load:
 * the platform binds secrets to the environment at run time.
 */
export const PUBLIC_API_KEY = defineSecret('PUBLIC_API_KEY');
export const CF_ACCESS_CLIENT_ID = defineSecret('CF_ACCESS_CLIENT_ID');
export const CF_ACCESS_CLIENT_SECRET = defineSecret('CF_ACCESS_CLIENT_SECRET');
/** The TypeSafe API key of article tagging; bound only to the tagging triggers. */
export const TYPESAFE_API_KEY = defineSecret('TYPESAFE_API_KEY');
/** The Gemini API key of new-tag proposals and tag descriptions; bound only to the tagging triggers. */
export const GEMINI_API_KEY = defineSecret('GEMINI_API_KEY');
export const GATEWAY_URL = defineString('GATEWAY_URL', {
  description: 'Base URL of the gateway worker that archives saved articles. Required; there is no default.',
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

/** The gateway URL, or an error that names GATEWAY_URL when it is not configured. */
export function getGatewayUrl(): string {
  return requireConfig(GATEWAY_URL);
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
