package cn.flying.verifier.internal;

import cn.flying.verifier.resolver.Resolution;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.regex.Pattern;

/**
 * Stateless validation primitives shared across internal proof verification collaborators.
 */
public final class ProofValidationSupport {

    public static final Pattern TRANSACTION_HASH = Pattern.compile("^(?:0x)?[0-9A-Fa-f]{64}$");

    private ProofValidationSupport() {
    }

    /** Parses an RFC 3339 offset timestamp and rejects values later than {@code now}. */
    public static boolean effectiveAtValid(String value, Instant now) {
        if (!hasBoundedText(value, 128) || now == null) {
            return false;
        }
        try {
            return !OffsetDateTime.parse(value).toInstant().isAfter(now);
        } catch (DateTimeParseException e) {
            return false;
        }
    }

    /** Compares two RFC 3339 timestamps by instant rather than presentation offset. */
    public static boolean sameInstant(String left, String right) {
        if (!hasBoundedText(left, 128) || !hasBoundedText(right, 128)) {
            return false;
        }
        try {
            return OffsetDateTime.parse(left).toInstant().equals(OffsetDateTime.parse(right).toInstant());
        } catch (DateTimeParseException e) {
            return false;
        }
    }

    /** Returns a bounded dependency diagnostic without leaking raw response payloads. */
    public static String safeResolutionMessage(Resolution<?> resolution, String fallback) {
        if (resolution == null || resolution.message() == null || resolution.message().isBlank()) {
            return fallback;
        }
        String message = resolution.message().trim();
        return message.length() <= 256 ? message : message.substring(0, 256);
    }

    /** Matches a non-null string against a compiled regular expression. */
    public static boolean matches(Pattern pattern, String value) {
        return value != null && pattern.matcher(value).matches();
    }

    /** Checks one non-blank bounded text field free of ISO control characters. */
    public static boolean hasBoundedText(String value, int maxLength) {
        return value != null
                && !value.isBlank()
                && value.length() <= maxLength
                && !containsControlCharacter(value);
    }

    /** Detects ISO control characters in reportable path or metadata evidence. */
    public static boolean containsControlCharacter(String value) {
        return value != null && value.chars().anyMatch(Character::isISOControl);
    }

    /** Converts null to an empty string for safe comparisons and evidence rendering. */
    public static String orEmpty(String value) {
        return value == null ? "" : value;
    }
}
