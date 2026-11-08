# Security & Google Play Store Readiness Rules

1. **Cryptographic Standards**:
   - Never use deprecated or weak algorithms (`MD5`, `SHA-1`, `AES/ECB`, `AES/CBC` without MAC, or `java.util.Random`).
   - Always use `java.security.SecureRandom` for session IDs, salts, and ephemeral key generation.
   - Use ECDH (`EC` with `secp256r1`) + `HKDF-SHA256` for session key derivation and `AES/GCM/NoPadding` with 128-bit authentication tags for authenticated encryption of APDU payload chunks.
   - Verify full-payload integrity via streaming `SHA-256` before marking a transfer as `Completed`.

2. **Defensive Parsing & Resource Bounds**:
   - All incoming APDU frames are untrusted input. Validate frame length, magic header, protocol version, command instruction (`INS`), chunk index bounds (`0 <= chunkIndex < totalChunks`), and declared payload size before allocating buffers.
   - Enforce `ReceiveExpectation.maxBytes` strictly and verify available disk space (`File.usableSpace`) before accepting multi-megabyte or gigabyte transfers.
   - Prevent path traversal when saving received files by sanitizing any sender-suggested file names (`File(name).name.replace(Regex("[^a-zA-Z0-9._-]"), "_")`).

3. **Google Play Store Compliance**:
   - Target SDK 35 (`compileSdk = 35`, `targetSdk = 35`) with full backwards compatibility down to `minSdk = 21` (library) / `minSdk = 23` (app).
   - Maintain complete `consumer-rules.pro` in `:nfc-datalink` and `proguard-rules.pro` in `:app` so R8 minification (`isMinifyEnabled = true`) succeeds without stripping reflection or serialization entry points.
   - Declare only necessary permissions (`android.permission.NFC`, `android.permission.VIBRATE`) and proper `<uses-feature android:name="android.hardware.nfc" android:required="true" />`.

