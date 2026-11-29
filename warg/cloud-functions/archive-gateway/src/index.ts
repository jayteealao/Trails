import { onRequest } from 'firebase-functions/v2/https';
import { initializeApp, getApps } from 'firebase-admin/app';
import { verifyApiKey } from './auth.js';
import { handleCreateUpload } from './create-upload.js';
import { handleFinalize } from './finalize.js';
import { functionSecrets } from './secrets.js';

// Initialize Firebase Admin (only once). The project is the one the function
// runs in (GCLOUD_PROJECT, set by the runtime and the emulators).
if (getApps().length === 0) {
  initializeApp();
}

/**
 * Main HTTP function handler.
 * Routes requests to appropriate handlers based on path.
 */
export const archiveGateway = onRequest(
  {
    // The old shared key is bound only while the key-rotation switch is on.
    secrets: functionSecrets()
  },
  async (req, res) => {
  // No CORS headers — this is an internal API called only by backend workers.
  // Reject preflight and non-POST methods.

  // Only allow POST
  if (req.method !== 'POST') {
    res.status(405).json({ error: 'Method not allowed' });
    return;
  }

  // Verify API key
  verifyApiKey(req, res, () => {
    const path = req.path;
    console.log(`[gateway] Handling ${req.method} ${path}`);

    switch (path) {
      case '/create-upload':
        handleCreateUpload(req, res);
        break;
      case '/finalize':
        handleFinalize(req, res);
        break;
      default:
        res.status(404).json({ error: 'Not found', path });
    }
  });
  }
);
