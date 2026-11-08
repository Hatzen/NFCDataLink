# Architecture & Public API Rules

1. **Strict Module Separation**:
   - `:nfc-datalink` must never depend on `:app` or Jetpack Compose UI libraries. It must remain a lightweight, reusable Android library (`com.android.library`) with minimal transitive dependencies (`kotlinx-coroutines-core`, `androidx.core:core-ktx`, `androidx.annotation`).
   - `:app` consumes `:nfc-datalink` strictly through its documented public API surface.

2. **Public API Surface & Documentation**:
   - Every public class, interface, enum, data class, and method in `:nfc-datalink` must have comprehensive KDoc comments explaining parameters, return values, exceptions, thread safety, and usage examples.
   - Support both idiomatic Kotlin (`StateFlow<TransferProgress>`, `SharedFlow<TransferEvent>`, `suspend` functions, DSL builders) and Java-friendly interoperability (`@JvmStatic`, `@JvmOverloads`, callback listener interfaces).

3. **Payload Format & Size Expectation Contracts**:
   - Every outgoing transfer is described by a `TransferPayload` + `PayloadDescriptor` (specifying `DataFormat`, MIME type, total byte length, target application filter, custom intent action, and metadata map).
   - Every receiver configures a `ReceiveExpectation` / `FilterConfig` that can enforce:
     - Expected `DataFormat` set (`PLAIN_TEXT`, `UTF8_JSON`, `BINARY`, `FILE`, `STREAM`, `CUSTOM_MIME`)
     - Expected size bounds (`exactBytes: Long?`, `minBytes: Long`, `maxBytes: Long`)
     - Allowed sender `applicationId` / package names
     - Required `intentAction` and `mimeType` patterns
   - Mismatches must be rejected during the handshake phase before any payload bytes are written to storage.

