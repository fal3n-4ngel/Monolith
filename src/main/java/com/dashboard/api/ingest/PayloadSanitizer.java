package com.dashboard.api.ingest;

import com.dashboard.api.config.AuditProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Bounds and scrubs a free-form {@code payload} map before it reaches BigQuery — entry count,
 * string length, and nesting depth, so an unbounded caller-supplied map can't turn into an
 * unbounded insert cost or a rejected row.
 */
@Component
public class PayloadSanitizer {

    /** Keys whose values are replaced wholesale, matched case-insensitively as substrings. */
    private static final Set<String> REDACTED_KEY_FRAGMENTS = Set.of(
            "password", "passwd", "secret", "token", "apikey", "api_key",
            "authorization", "credential", "privatekey", "private_key", "cookie", "session"
    );

    private static final String REDACTED = "[REDACTED]";
    private static final int MAX_ENCRYPTED_VALUE_LENGTH = 16_384;

    private final AuditProperties props;

    public PayloadSanitizer(AuditProperties props) {
        this.props = props;
    }

    public Map<String, Object> sanitize(Map<String, Object> input) {
        if (input == null || input.isEmpty()) {
            return Map.of();
        }
        return sanitizeMap(input, 0);
    }

    private Map<String, Object> sanitizeMap(Map<String, Object> input, int depth) {
        Map<String, Object> out = new LinkedHashMap<>();
        int kept = 0;
        boolean truncated = false;

        for (Map.Entry<String, Object> entry : input.entrySet()) {
            if (entry.getKey() == null) {
                continue;
            }
            if (kept >= props.maxMapEntries()) {
                truncated = true;
                break;
            }
            String key = truncate(entry.getKey(), 128);
            int maxLen = "encrypted".equals(key)
                    ? Math.max(props.maxValueLength(), MAX_ENCRYPTED_VALUE_LENGTH)
                    : props.maxValueLength();
            out.put(key, isRedacted(key) ? REDACTED : sanitizeValue(entry.getValue(), depth, maxLen));
            kept++;
        }
        if (truncated) {
            out.put("_truncatedKeys", input.size() - kept);
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private Object sanitizeValue(Object value, int depth, int maxLen) {
        return switch (value) {
            case null -> null;
            case String s -> truncate(s, maxLen);
            case Number n -> n;
            case Boolean b -> b;
            case Map<?, ?> m -> depth + 1 >= props.maxMapDepth()
                    ? REDACTED + "(depth)"
                    : sanitizeMap((Map<String, Object>) m, depth + 1);
            case Iterable<?> it -> sanitizeList(it, depth);
            default -> truncate(value.toString(), maxLen);
        };
    }

    private List<Object> sanitizeList(Iterable<?> input, int depth) {
        List<Object> out = new ArrayList<>();
        for (Object item : input) {
            if (out.size() >= props.maxMapEntries()) {
                break;
            }
            out.add(sanitizeValue(item, depth + 1, props.maxValueLength()));
        }
        return out;
    }

    private static boolean isRedacted(String key) {
        String lower = key.toLowerCase(Locale.ROOT).replace("-", "");
        return REDACTED_KEY_FRAGMENTS.stream().anyMatch(lower::contains);
    }

    private static String truncate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max) + "…";
    }
}
