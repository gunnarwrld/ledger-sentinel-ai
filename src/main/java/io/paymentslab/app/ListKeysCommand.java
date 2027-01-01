package io.paymentslab.app;

import io.paymentslab.api.Callers;
import java.io.PrintStream;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jooq.DSLContext;

/**
 * {@code list-keys --caller NAME}: prints key ids and timestamps. Never prints a key or a hash.
 */
public final class ListKeysCommand {

    public static final String USAGE = "usage: payments-lab list-keys --caller NAME";

    public record Options(String caller) {}

    private ListKeysCommand() {}

    public static Options parse(List<String> args) {
        Map<String, String> values = ApiKeyCli.parseFlags(args, Set.of("--caller"));
        return new Options(ApiKeyCli.required(values, "--caller"));
    }

    public static int run(DSLContext db, Options options, PrintStream out, PrintStream err) {
        Callers callers = new Callers();
        List<Callers.KeyInfo> keys;
        try {
            keys = callers.listKeys(db, options.caller());
        } catch (IllegalArgumentException refused) {
            err.println("error: " + refused.getMessage());
            return 1;
        }
        out.println("id created expires revoked last_used");
        for (Callers.KeyInfo key : keys) {
            out.println(key.id()
                    + " " + stamp(key.createdAt())
                    + " " + stamp(key.expiresAt())
                    + " " + stamp(key.revokedAt())
                    + " " + stamp(key.lastUsedAt()));
        }
        return 0;
    }

    private static String stamp(Object value) {
        return value == null ? "-" : value.toString();
    }
}
