package de.hartz.software.nfcdatalink.core.model

/**
 * Reason codes explaining why an incoming NFC transfer was rejected during the handshake phase.
 */
enum class RejectionReason(val wireCode: Byte) {
    NONE(0x00),
    FORMAT_NOT_ALLOWED(0x01),
    MIME_TYPE_NOT_ALLOWED(0x02),
    APPLICATION_ID_MISMATCH(0x03),
    INTENT_ACTION_MISMATCH(0x04),
    EXACT_SIZE_MISMATCH(0x05),
    SIZE_TOO_SMALL(0x06),
    SIZE_EXCEEDS_MAXIMUM(0x07),
    INSUFFICIENT_DISK_SPACE(0x08),
    SECURITY_POLICY_VIOLATION(0x09),
    CUSTOM_VALIDATOR_REJECTED(0x0A);

    companion object {
        @JvmStatic
        fun fromWireCode(code: Byte): RejectionReason {
            return values().firstOrNull { it.wireCode == code } ?: CUSTOM_VALIDATOR_REJECTED
        }
    }
}

/**
 * Outcome of evaluating a [ReceiveExpectation] against an incoming [PayloadDescriptor].
 */
sealed class FilterDecision {
    object Accepted : FilterDecision()
    data class Rejected(
        val reason: RejectionReason,
        val message: String
    ) : FilterDecision()
}

/**
 * Defines strict expectations and intent/application filters for incoming NFC transfers.
 *
 * Host applications embedding `:nfc-datalink` use [ReceiveExpectation] to specify the exact
 * amount of data, size bounds, expected [DataFormat], MIME type patterns, originating
 * `applicationId`, and `intentAction` they are willing to receive. Any non-conforming
 * peer is rejected immediately during the handshake before payload bytes are transferred.
 *
 * @property allowedFormats Set of accepted [DataFormat]s. Empty set accepts all formats.
 * @property allowedMimeTypes Set of accepted MIME types or wildcards (e.g., `"text/plain"`). Empty set accepts all.
 * @property allowedApplicationIds Set of accepted sender application IDs. Empty set accepts all apps.
 * @property requiredIntentAction Optional intent action string that the sender must match.
 * @property expectedExactBytes Optional exact byte length required by the receiver.
 * @property minExpectedBytes Minimum acceptable payload size in bytes (default `0`).
 * @property maxExpectedBytes Maximum acceptable payload size in bytes (default `10 GB`).
 * @property customValidator Optional predicate for custom application-specific header validation.
 */
data class ReceiveExpectation @JvmOverloads constructor(
    val allowedFormats: Set<DataFormat> = emptySet(),
    val allowedMimeTypes: Set<String> = emptySet(),
    val allowedApplicationIds: Set<String> = emptySet(),
    val requiredIntentAction: String? = null,
    val expectedExactBytes: Long? = null,
    val minExpectedBytes: Long = 0L,
    val maxExpectedBytes: Long = DEFAULT_MAX_BYTES,
    val customValidator: ((PayloadDescriptor) -> FilterDecision)? = null
) {
    init {
        require(minExpectedBytes >= 0L) { "minExpectedBytes must be >= 0" }
        require(maxExpectedBytes >= minExpectedBytes) { "maxExpectedBytes must be >= minExpectedBytes" }
        if (expectedExactBytes != null) {
            require(expectedExactBytes >= 0L) { "expectedExactBytes must be >= 0" }
        }
    }

    /**
     * Evaluates whether the incoming [descriptor] satisfies all configured filters and size expectations.
     */
    fun evaluate(descriptor: PayloadDescriptor, availableDiskBytes: Long = Long.MAX_VALUE): FilterDecision {
        if (allowedFormats.isNotEmpty()) {
            val formatMatches = descriptor.format in allowedFormats ||
                (descriptor.format == DataFormat.STREAM && DataFormat.FILE in allowedFormats) ||
                (descriptor.format == DataFormat.FILE && DataFormat.STREAM in allowedFormats)
            if (!formatMatches) {
                return FilterDecision.Rejected(
                    RejectionReason.FORMAT_NOT_ALLOWED,
                    "Format ${descriptor.format} is not in allowed formats: $allowedFormats"
                )
            }
        }

        if (allowedMimeTypes.isNotEmpty() && !matchesMimeTypes(descriptor.mimeType, allowedMimeTypes)) {
            return FilterDecision.Rejected(
                RejectionReason.MIME_TYPE_NOT_ALLOWED,
                "MIME type '${descriptor.mimeType}' is not allowed by filter: $allowedMimeTypes"
            )
        }

        if (allowedApplicationIds.isNotEmpty() && descriptor.applicationId !in allowedApplicationIds) {
            return FilterDecision.Rejected(
                RejectionReason.APPLICATION_ID_MISMATCH,
                "Sender applicationId '${descriptor.applicationId}' is not in allowed set: $allowedApplicationIds"
            )
        }

        if (requiredIntentAction != null && descriptor.intentAction != requiredIntentAction) {
            return FilterDecision.Rejected(
                RejectionReason.INTENT_ACTION_MISMATCH,
                "Expected intentAction '$requiredIntentAction', but got '${descriptor.intentAction}'"
            )
        }

        if (expectedExactBytes != null && descriptor.totalBytes != expectedExactBytes) {
            return FilterDecision.Rejected(
                RejectionReason.EXACT_SIZE_MISMATCH,
                "Expected exact size of $expectedExactBytes bytes, but sender offered ${descriptor.totalBytes} bytes"
            )
        }

        if (descriptor.totalBytes < minExpectedBytes) {
            return FilterDecision.Rejected(
                RejectionReason.SIZE_TOO_SMALL,
                "Payload size ${descriptor.totalBytes} bytes is below minimum $minExpectedBytes bytes"
            )
        }

        if (descriptor.totalBytes > maxExpectedBytes) {
            return FilterDecision.Rejected(
                RejectionReason.SIZE_EXCEEDS_MAXIMUM,
                "Payload size ${descriptor.totalBytes} bytes exceeds maximum $maxExpectedBytes bytes"
            )
        }

        if (descriptor.totalBytes > availableDiskBytes) {
            return FilterDecision.Rejected(
                RejectionReason.INSUFFICIENT_DISK_SPACE,
                "Payload requires ${descriptor.totalBytes} bytes, but only $availableDiskBytes bytes are available"
            )
        }

        customValidator?.let { validator ->
            val customDecision = validator(descriptor)
            if (customDecision is FilterDecision.Rejected) {
                return customDecision
            }
        }

        return FilterDecision.Accepted
    }

    private fun matchesMimeTypes(actualMime: String, patterns: Set<String>): Boolean {
        val normalizedActual = actualMime.substringBefore(';').trim().lowercase()
        return patterns.any { pattern ->
            val normalizedPattern = pattern.substringBefore(';').trim().lowercase()
            when {
                normalizedPattern == "*/*" || normalizedPattern == "*" -> true
                normalizedPattern.endsWith("/*") -> {
                    val prefix = normalizedPattern.removeSuffix("*")
                    normalizedActual.startsWith(prefix)
                }
                else -> normalizedActual == normalizedPattern
            }
        }
    }

    companion object {
        /** Default maximum single transfer limit: 10 GiB. */
        const val DEFAULT_MAX_BYTES: Long = 10L * 1024L * 1024L * 1024L

        /** Convenience factory for expecting plain text up to [maxBytes]. */
        @JvmStatic
        @JvmOverloads
        fun forText(
            maxBytes: Long = 10L * 1024L * 1024L,
            allowedAppId: String? = null,
            intentAction: String? = null
        ): ReceiveExpectation = ReceiveExpectation(
            allowedFormats = setOf(DataFormat.PLAIN_TEXT),
            allowedApplicationIds = allowedAppId?.let { setOf(it) } ?: emptySet(),
            requiredIntentAction = intentAction,
            maxExpectedBytes = maxBytes
        )

        /** Convenience factory for expecting binary or file data with an optional exact byte length. */
        @JvmStatic
        @JvmOverloads
        fun forBinaryOrFile(
            expectedExactBytes: Long? = null,
            maxBytes: Long = DEFAULT_MAX_BYTES,
            allowedAppId: String? = null,
            intentAction: String? = null
        ): ReceiveExpectation = ReceiveExpectation(
            allowedFormats = setOf(DataFormat.BINARY, DataFormat.FILE, DataFormat.STREAM),
            allowedApplicationIds = allowedAppId?.let { setOf(it) } ?: emptySet(),
            requiredIntentAction = intentAction,
            expectedExactBytes = expectedExactBytes,
            maxExpectedBytes = maxBytes
        )
    }
}

