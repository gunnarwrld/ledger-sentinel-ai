package io.paymentslab.api;

import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Resolves {@code X-Request-Id}. The header is untrusted: only a short safe token is kept.
 * Anything else is replaced with a UUIDv4 and the original value is never echoed or logged.
 */
public final class RequestIds {

    static final Pattern SAFE = Pattern.compile("^[A-Za-z0-9._-]{8,64}$");

    private RequestIds() {}

    public static String resolve(String header) {
        if (header != null && SAFE.matcher(header).matches()) {
            return header;
        }
        return UUID.randomUUID().toString();
    }
}
