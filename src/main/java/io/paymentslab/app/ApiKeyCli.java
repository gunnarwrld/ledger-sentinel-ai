package io.paymentslab.app;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Shared flag parsing for the API-key maintenance commands. Keys are never accepted as arguments. */
final class ApiKeyCli {

    private ApiKeyCli() {}

    static Map<String, String> parseFlags(List<String> args, Set<String> allowed) {
        Map<String, String> values = new HashMap<>();
        for (int i = 0; i < args.size(); i += 2) {
            String flag = args.get(i);
            if (!allowed.contains(flag)) {
                throw new IllegalArgumentException("unknown option " + flag);
            }
            if (i + 1 >= args.size()) {
                throw new IllegalArgumentException(flag + " needs a value");
            }
            if (values.putIfAbsent(flag, args.get(i + 1)) != null) {
                throw new IllegalArgumentException(flag + " given twice");
            }
        }
        return values;
    }

    static String required(Map<String, String> values, String flag) {
        String value = values.get(flag);
        if (value == null) {
            throw new IllegalArgumentException(flag + " is required");
        }
        return value;
    }

    static UUID parseUuid(String flag, String value) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(flag + " must be a UUID");
        }
    }
}
