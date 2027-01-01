package io.paymentslab.app;

import io.paymentslab.api.Caller;
import io.paymentslab.api.Callers;
import java.io.PrintStream;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jooq.DSLContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** {@code revoke-caller --caller NAME}: revokes every key of that caller. */
public final class RevokeCallerCommand {

    public static final String USAGE = "usage: payments-lab revoke-caller --caller NAME";

    private static final Logger log = LoggerFactory.getLogger(RevokeCallerCommand.class);

    public record Options(String caller) {}

    private RevokeCallerCommand() {}

    public static Options parse(List<String> args) {
        Map<String, String> values = ApiKeyCli.parseFlags(args, Set.of("--caller"));
        return new Options(ApiKeyCli.required(values, "--caller"));
    }

    public static int run(DSLContext db, Options options, PrintStream out, PrintStream err) {
        Caller caller;
        try {
            caller = new Callers().revokeCaller(db, options.caller());
        } catch (IllegalArgumentException refused) {
            err.println("error: " + refused.getMessage());
            return 1;
        }
        log.info("revoked API keys for caller {} ({})", caller.name(), caller.id());
        out.println("Revoked API keys for caller " + caller.name() + " (" + caller.id() + ").");
        return 0;
    }
}
