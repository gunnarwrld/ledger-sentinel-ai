package io.paymentslab.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.paymentslab.ledger.InvariantChecker;
import io.paymentslab.payments.IdempotencyPurge;
import io.paymentslab.platform.AppConfig;
import io.paymentslab.platform.Migrations;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.ToIntFunction;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.output.MigrateResult;
import org.jooq.CloseableDSLContext;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Entry point: {@code serve} (default), {@code migrate}, {@code check-invariants}, {@code create-caller},
 * {@code rotate-key}, {@code revoke-key}, {@code revoke-caller}, {@code list-keys},
 * {@code enable-idempotency-purge}, {@code purge-idempotency} or {@code disable-idempotency-purge}.
 */
public final class Main {

    private static final Logger log = LoggerFactory.getLogger(Main.class);

    private Main() {}

    public static void main(String[] args) {
        AppConfig config = AppConfig.fromEnv(System.getenv());
        String command = args.length == 0 ? "serve" : args[0];
        switch (command) {
            case "serve" -> serve(config);
            case "migrate" -> migrate(config);
            case "check-invariants" -> System.exit(checkInvariants(config, System.out,
                    List.of(args).subList(1, args.length), System.err));
            case "create-caller" -> System.exit(createCaller(config, List.of(args).subList(1, args.length)));
            case "rotate-key" -> System.exit(ownerCommand(config, List.of(args).subList(1, args.length),
                    RotateKeyCommand::parse, RotateKeyCommand.USAGE, RotateKeyCommand::run));
            case "revoke-key" -> System.exit(ownerCommand(config, List.of(args).subList(1, args.length),
                    RevokeKeyCommand::parse, RevokeKeyCommand.USAGE, RevokeKeyCommand::run));
            case "revoke-caller" -> System.exit(ownerCommand(config, List.of(args).subList(1, args.length),
                    RevokeCallerCommand::parse, RevokeCallerCommand.USAGE, RevokeCallerCommand::run));
            case "list-keys" -> System.exit(ownerCommand(config, List.of(args).subList(1, args.length),
                    ListKeysCommand::parse, ListKeysCommand.USAGE, ListKeysCommand::run));
            case "purge-idempotency" -> purgeIdempotency(config);
            case "enable-idempotency-purge" -> withMaintenanceDb(config, IdempotencyPurge::enable);
            case "disable-idempotency-purge" -> withMaintenanceDb(config, db -> {
                IdempotencyPurge.disable(db);
                return 0;
            });
            default -> {
                System.err.println("usage: payments-lab [serve | migrate | check-invariants | enable-idempotency-purge | purge-idempotency"
                        + " | disable-idempotency-purge | create-caller --role CUSTOMER|OPERATOR --name NAME"
                        + " | rotate-key --caller NAME [--grace-hours N] | revoke-key --key-id UUID"
                        + " | revoke-caller --caller NAME | list-keys --caller NAME]");
                System.exit(2);
            }
        }
    }

    private static void serve(AppConfig config) {
        log.info("starting with {}", config);
        App app = App.start(config);
        Runtime.getRuntime().addShutdownHook(new Thread(app::close, "shutdown"));
        log.info("listening on port {}", app.port());
    }

    private static void migrate(AppConfig config) {
        // Not through the app's pool: Flyway needs two connections at once, and DB_POOL_SIZE may be 1.
        Flyway flyway = Migrations.flyway(config.dbUrl(), config.dbMigrationUser(), config.dbMigrationPassword());
        MigrateResult result = flyway.migrate();
        // result.targetSchemaVersion is null when nothing was applied, so ask Flyway directly.
        MigrationInfo current = flyway.info().current();
        log.info("applied {} migration(s); schema now at version {}",
                result.migrationsExecuted, current == null ? "none" : current.getVersion());
    }

    /**
     * Prints one line per invariant violation (DESIGN §5), as the migration user. Exit code 0 when
     * there is none, 1 otherwise. The upgrade runbook runs it before traffic returns.
     */
    static int checkInvariants(AppConfig config, PrintStream out) {
        return checkInvariants(config, out, List.of(), System.err);
    }

    static int checkInvariants(AppConfig config, PrintStream out, List<String> args) {
        return checkInvariants(config, out, args, System.err);
    }

    /**
     * Prints one line per invariant violation (DESIGN §5), as the migration user. Exit code 0 when
     * there is none, 1 otherwise, 2 on a bad flag. The upgrade runbook runs it before traffic returns.
     */
    static int checkInvariants(AppConfig config, PrintStream out, List<String> args, PrintStream err) {
        boolean json = false;
        for (String arg : args) {
            if ("--json".equals(arg)) {
                json = true;
            } else {
                err.println("error: unknown flag " + arg);
                err.println("usage: payments-lab check-invariants [--json]");
                return 2;
            }
        }
        List<InvariantChecker.Violation> violations = new ArrayList<>();
        List<InvariantChecker.TrialBalance> trial = new ArrayList<>();
        withMaintenanceDb(config, db -> {
            InvariantChecker.inReadOnlySnapshot(db, tx -> {
                InvariantChecker checker = new InvariantChecker();
                violations.addAll(checker.check(tx));
                trial.addAll(checker.trialBalance(tx));
                return 0;
            });
            return 0;
        });
        if (json) {
            try {
                out.println(new ObjectMapper().writeValueAsString(jsonBody(violations, trial)));
            } catch (Exception e) {
                err.println("error: could not write JSON");
                return 1;
            }
        } else {
            violations.forEach(v -> out.println(v.invariant() + " " + v.detail()));
            for (InvariantChecker.TrialBalance row : trial) {
                out.println("trial " + row.currency()
                        + " customer " + row.customerBalanceSumMinor()
                        + " system " + row.systemBalanceSumMinor()
                        + " net " + row.netBalanceSumMinor()
                        + " accounts " + row.accountCount()
                        + " entries " + row.journalEntryCount()
                        + " postings " + row.postingCount()
                        + " pendingOutbox " + row.pendingOutboxCount()
                        + " deadOutbox " + row.deadOutboxCount());
            }
        }
        log.info("{} invariant violation(s)", violations.size());
        return violations.isEmpty() ? 0 : 1;
    }

    private static Map<String, Object> jsonBody(
            List<InvariantChecker.Violation> violations, List<InvariantChecker.TrialBalance> trial) {
        List<Map<String, String>> violationRows = new ArrayList<>();
        for (InvariantChecker.Violation violation : violations) {
            Map<String, String> row = new LinkedHashMap<>();
            row.put("invariant", violation.invariant());
            row.put("detail", violation.detail());
            violationRows.add(row);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("violations", violationRows);
        body.put("trialBalance", trial);
        return body;
    }

    /** Package-private for {@code MaintenanceCommandsSpec}. */
    static int purgeIdempotency(AppConfig config) {
        return withMaintenanceDb(config, db -> IdempotencyPurge.run(db, 500));
    }

    /**
     * Maintenance commands connect as the migration user: the runtime role cannot delete snapshots
     * or touch the purge gate (ADR 0011). One connection, not a pool.
     */
    static int withMaintenanceDb(AppConfig config, ToIntFunction<DSLContext> work) {
        try (CloseableDSLContext db = DSL.using(config.dbUrl(), config.dbMigrationUser(), config.dbMigrationPassword())) {
            return work.applyAsInt(db);
        }
    }

    private static int createCaller(AppConfig config, List<String> args) {
        CreateCallerCommand.Options options;
        try {
            options = CreateCallerCommand.parse(args);
        } catch (IllegalArgumentException e) {
            System.err.println("error: " + e.getMessage());
            System.err.println(CreateCallerCommand.USAGE);
            return 2;
        }
        // One insert needs one connection, not a pool.
        try (CloseableDSLContext db = DSL.using(config.dbUrl(), config.dbMigrationUser(), config.dbMigrationPassword())) {
            return CreateCallerCommand.run(db, options, System.out, System.err);
        }
    }

    /** Key commands run as the schema owner: the runtime role cannot insert, rotate or revoke keys. */
    private static <T> int ownerCommand(AppConfig config, List<String> args,
                                        java.util.function.Function<List<String>, T> parse, String usage,
                                        OwnerCommand<T> run) {
        T options;
        try {
            options = parse.apply(args);
        } catch (IllegalArgumentException e) {
            System.err.println("error: " + e.getMessage());
            System.err.println(usage);
            return 2;
        }
        try (CloseableDSLContext db = DSL.using(config.dbUrl(), config.dbMigrationUser(), config.dbMigrationPassword())) {
            return run.run(db, options, System.out, System.err);
        }
    }

    @FunctionalInterface
    private interface OwnerCommand<T> {
        int run(DSLContext db, T options, PrintStream out, PrintStream err);
    }
}
