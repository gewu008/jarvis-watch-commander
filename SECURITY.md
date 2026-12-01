# Security & Privacy Policy

## Credential Hygiene

1. **Never commit secrets or local device configuration**:
   - `config.local.json` (contains generated `auth_token` and your private LAN `server_url`)
   - `config.json` (contains your local proxy settings)
   - `vertex_sa.local.json` (GCP Service Account JSON private key)
   - `watch-app/signing/` (Android `.jks` keystore and `keystore.properties`)
   - All of the above are listed in `.gitignore`.

2. **Minimal-Privilege GCP Service Account**:
   When using the standalone Watch Vertex AI brain, create a dedicated Service Account with only the required roles:
   - `roles/aiplatform.user` (Vertex AI User)
   - `roles/serviceusage.serviceUsageConsumer` (for `x-goog-user-project` Cloud Text-to-Speech quota/billing)

3. **Watch On-Device Storage**:
   - GCP credentials (`vertex_sa.json`) and local memos (`watch_memos.json`) are stored strictly inside Android private app storage (`Context.filesDir`, `MODE_PRIVATE`) with `android:allowBackup="false"` in `AndroidManifest.xml`.
   - OAuth2 RS256 tokens are signed directly on-device via standard `java.security` APIs and held only in memory with automatic expiry renewal.
   - Local memos never auto-sync to the PC Commander; syncing occurs only when explicitly triggered by voice.

4. **LAN / OTA Endpoints**:
   - All Commander APIs (`/api/fleet`, `/api/voice`, `/api/action`, `/api/provision/vertex`, `/api/apk/info`, `/api/apk/latest`, `/ws`) require a Bearer `auth_token` checked via constant-time `secrets.compare_digest`.
