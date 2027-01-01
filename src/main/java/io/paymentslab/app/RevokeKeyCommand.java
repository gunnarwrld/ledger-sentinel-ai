package io.paymentslab.app;

import io.paymentslab.api.Callers;
import java.io.PrintStream;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.jooq.DSLContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** {@code revoke-key --key-id UUID}: sets revoked_at once. Repeating the call changes nothing. */
public final class RevokeKeyCommand {

    public static final String USAGE = "usage: payments-lab revoke-key --key-id UUID";

    private static final Logger log = LoggerFactory.getLogger(RevokeKeyCommand.class);

    public record Options(UUID keyId) {}

    private RevokeKeyCommand() {}

    public static Options parse(List<String> args) {
        Map<String, String> values = ApiKeyCli.parseFlags(args, Set.of("--key-id"));
        return new Options(ApiKeyCli.parseUuid("--key-id", ApiKeyCli.required(values, "--key-id")));
    }

    public static int run(DSLContext db, Options options, PrintStream out, PrintStream err) {
        try {
            new Callers().revokeKey(db, options.keyId());
        } catch (IllegalArgumentException refused) {
            err.println("error: " + refused.getMessage());
            return 1;
        }
        log.info("revoked API key {}", options.keyId());
        out.println("Revoked API key " + options.keyId() + ".");
        return 0;
    }
}
