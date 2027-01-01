package io.paymentslab.app;

import io.paymentslab.api.Callers;
import java.io.PrintStream;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jooq.DSLContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@code rotate-key --caller NAME [--grace-hours N]}: prints the new key once on stdout.
 * The key never goes to the log.
 */
public final class RotateKeyCommand {

    public static final String USAGE = "usage: payments-lab rotate-key --caller NAME [--grace-hours N]";

    private static final Logger log = LoggerFactory.getLogger(RotateKeyCommand.class);

    public record Options(String caller, int graceHours) {}

    private RotateKeyCommand() {}

    public static Options parse(List<String> args) {
        Map<String, String> values = ApiKeyCli.parseFlags(args, Set.of("--caller", "--grace-hours"));
        String caller = ApiKeyCli.required(values, "--caller");
        int graceHours = 24;
        if (values.containsKey("--grace-hours")) {
            graceHours = parseGraceHours(values.get("--grace-hours"));
        }
        return new Options(caller, graceHours);
    }

    public static int run(DSLContext db, Options options, PrintStream out, PrintStream err) {
        Callers.Rotated rotated;
        try {
            rotated = new Callers().rotate(db, options.caller(), options.graceHours());
        } catch (IllegalArgumentException refused) {
            err.println("error: " + refused.getMessage());
            return 1;
        }
        log.info("rotated key for caller {} ({}); new key id {}; grace {} hour(s)",
                rotated.caller().name(), rotated.caller().id(), rotated.keyId(), rotated.graceHours());
        out.println("Rotated API key for caller " + rotated.caller().name()
                + " (" + rotated.caller().id() + ").");
        out.println("New key id: " + rotated.keyId());
        out.println("API key (shown only now; only its hash is stored):");
        out.println(rotated.apiKey());
        return 0;
    }

    private static int parseGraceHours(String raw) {
        int value;
        try {
            value = Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("grace-hours must be an integer between 0 and 720");
        }
        if (value < 0) {
            throw new IllegalArgumentException("grace-hours must not be negative");
        }
        if (value > 720) {
            throw new IllegalArgumentException("grace-hours must be at most 720");
        }
        return value;
    }
}
