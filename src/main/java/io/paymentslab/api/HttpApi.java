package io.paymentslab.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.paymentslab.fraud.FraudLimits;
import io.paymentslab.fraud.FraudScreen;
import io.paymentslab.fraud.RedisVelocityStore;
import io.paymentslab.ledger.AccountBalanceNotZeroException;
import io.paymentslab.ledger.AccountLifecycleService;
import io.paymentslab.ledger.AccountNotActiveException;
import io.paymentslab.ledger.AccountNotFoundException;
import io.paymentslab.ledger.AccountOpening;
import io.paymentslab.ledger.AccountQueries;
import io.paymentslab.ledger.AccountQueries.AccountView;
import io.paymentslab.ledger.AccountQueries.StatementLine;
import io.paymentslab.ledger.AccountStateTransitionException;
import io.paymentslab.ledger.AccountStatus;
import io.paymentslab.ledger.FundingService;
import io.paymentslab.ledger.InsufficientFundsException;
import io.paymentslab.ledger.LedgerService;
import io.paymentslab.ledger.PostedEntry;
import io.paymentslab.ledger.SystemAccounts;
import io.paymentslab.money.TransferAmount;
import io.paymentslab.outbox.OutboxWriter;
import io.paymentslab.payments.AccountNotVisibleException;
import io.paymentslab.payments.HoldSourceNotOwnedException;
import io.paymentslab.payments.Idempotency;
import io.paymentslab.payments.IdempotencyKeyExpiredException;
import io.paymentslab.payments.IdempotencyKeyReusedException;
import io.paymentslab.payments.InvalidStateTransitionException;
import io.paymentslab.payments.RequestFingerprint;
import io.paymentslab.payments.RequestInProgressException;
import io.paymentslab.payments.Transfer;
import io.paymentslab.payments.TransferCommand;
import io.paymentslab.payments.TransferNotFoundException;
import io.paymentslab.payments.TransferService;
import io.paymentslab.platform.ContentionException;
import io.paymentslab.platform.FaultInjector;
import io.paymentslab.platform.HealthService;
import io.paymentslab.platform.Metrics;
import io.paymentslab.platform.RuntimeDbUserGate;
import io.paymentslab.platform.TxRunner;
import java.io.UncheckedIOException;
import java.sql.SQLTransientConnectionException;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Currency;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.regex.Pattern;
import org.jooq.DSLContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import spark.Filter;
import spark.Request;
import spark.Response;
import spark.Route;
import spark.Service;
import spark.route.HttpMethod;

/** The only class that knows about SparkJava (docs/adr/0001). */
public final class HttpApi {

    private static final Logger log = LoggerFactory.getLogger(HttpApi.class);

    private static final String JSON = "application/json";
    private static final String PROBLEM_JSON = "application/problem+json";
    private static final String PROMETHEUS = "text/plain; version=0.0.4; charset=utf-8";
    private static final String CALLER = "caller";
    private static final String REQUEST_ID = "requestId";
    private static final String STARTED_AT = "startedAt";
    private static final int DEFAULT_LIMIT = 50;
    private static final int MAX_LIMIT = 200;
    /** Largest body a POST may declare. The check reads Content-Length only, so the body is never buffered. */
    static final long MAX_BODY_BYTES = 16 * 1024;
    /** Spark keeps filters in its route table; they aren't operations. */
    private static final Set<HttpMethod> FILTERS = EnumSet.of(HttpMethod.before, HttpMethod.after, HttpMethod.afterafter);

    // Idempotency scopes (caller, operation, key); DESIGN §6.
    private static final String OPEN_ACCOUNT = "account.create";
    private static final String FUND_ACCOUNT = "funding.create";
    private static final String CREATE_TRANSFER = "transfer.create";
    private static final String REVERSE_TRANSFER = "transfer.reverse";
    private static final String REVIEW_TRANSFER = "transfer.review";
    private static final String CHANGE_ACCOUNT_STATUS = "account.status";
    private static final Pattern IDEMPOTENCY_KEY = Pattern.compile("[!-~]{8,255}");
    private static final Set<String> OPEN_ACCOUNT_FIELDS = Set.of("currency");
    private static final Set<String> FUNDING_FIELDS = Set.of("accountId", "amountMinor", "currency");
    private static final Set<String> TRANSFER_FIELDS =
            Set.of("sourceAccountId", "destinationAccountId", "amountMinor", "currency", "reference");
    private static final Set<String> REVIEW_FIELDS = Set.of("decision", "note");
    private static final Set<String> ACCOUNT_STATUS_FIELDS = Set.of("status", "reason");
    private static final List<String> ACCOUNT_STATUSES = List.of("ACTIVE", "FROZEN", "CLOSED");
    private static final List<String> REVIEW_DECISIONS = List.of("APPROVE", "DECLINE");
    /** Templates used as metric labels. A raw URI would put account and transfer ids in Prometheus. */
    private static final List<String> ROUTE_TEMPLATES = List.of(
            "/health/live",
            "/health/ready",
            "/metrics",
            "/v1/accounts",
            "/v1/accounts/{accountId}",
            "/v1/accounts/{accountId}/entries",
            "/v1/admin/fundings",
            "/v1/transfers",
            "/v1/transfers/{transferId}",
            "/v1/transfers/{transferId}/reversal",
            "/v1/admin/reviews/{transferId}",
            "/v1/admin/accounts/{accountId}/status");
    private static final int MAX_REFERENCE = 140;
    private static final int MAX_REVIEW_NOTE = 500;
    private static final int MAX_STATUS_REASON = 200;

    private final Service http;
    private final String bindAddress;
    private final int requestedPort;
    private final HealthService health;
    private final DSLContext db;
    private final RuntimeDbUserGate dbUser;
    private final Callers callers = new Callers();
    private final AccountQueries accounts = new AccountQueries();
    private final AccountOpening accountOpening = new AccountOpening();
    private final AccountLifecycleService accountLifecycle = new AccountLifecycleService();
    private final FundingService funding = new FundingService(new LedgerService());
    private final Idempotency idempotency;
    private final TransferService transfers;
    private final FraudScreen fraud;
    private final Metrics metrics;
    private final ObjectMapper json = new ObjectMapper();
    private final AtomicReference<Exception> startupFailure = new AtomicReference<>();

    public HttpApi(String bindAddress, int port, HealthService health, DSLContext db) {
        this(bindAddress, port, health, db, FaultInjector.NONE);
    }

    public HttpApi(String bindAddress, int port, HealthService health, DSLContext db, FaultInjector faults) {
        this(bindAddress, port, health, db, faults,
                new FraudScreen(FraudLimits.defaults(), new RedisVelocityStore("redis://127.0.0.1:1", Clock.systemUTC())));
    }

    public HttpApi(String bindAddress, int port, HealthService health, DSLContext db, FaultInjector faults, FraudScreen fraud) {
        this(bindAddress, port, health, db, faults, fraud, RuntimeDbUserGate.OPEN);
    }

    public HttpApi(String bindAddress, int port, HealthService health, DSLContext db, FaultInjector faults, FraudScreen fraud,
            RuntimeDbUserGate dbUser) {
        this(bindAddress, port, health, db, faults, fraud, dbUser, Metrics.NOOP);
    }

    public HttpApi(String bindAddress, int port, HealthService health, DSLContext db, FaultInjector faults, FraudScreen fraud,
            RuntimeDbUserGate dbUser, Metrics metrics) {
        this.bindAddress = bindAddress;
        this.dbUser = dbUser;
        this.requestedPort = port;
        this.health = health;
        this.db = db;
        this.fraud = fraud;
        this.metrics = metrics;
        this.idempotency = new Idempotency(new TxRunner(db, this.metrics), faults, this.metrics);
        this.transfers = new TransferService(new LedgerService(), accounts, new OutboxWriter(), faults, fraud);
        this.http = Service.ignite().ipAddress(bindAddress).port(port);
        // Spark's default handler calls System.exit(100) from a background thread when the
        // server cannot start (for example, the port is taken). Record the failure instead and
        // rethrow it from start(). Must be set before the first route, which starts the server.
        http.initExceptionHandler(startupFailure::set);
    }

    /** Registers routes and blocks until the server is listening or has failed to start. */
    public void start() {
        // First, so every answer, including health, 4xx and unknown routes, carries a request id.
        http.before(guarded((Filter) this::assignRequestId));
        http.afterAfter(guarded((Filter) this::finishRequest));
        http.before(guarded((Filter) this::closeAfterChunkedBody));

        http.get("/health/live", guarded((request, response) -> {
            response.type(JSON);
            return json.writeValueAsString(Map.of("status", "UP"));
        }));
        http.get("/health/ready", guarded((request, response) -> {
            HealthService.Readiness readiness = health.readiness();
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("status", readiness.ready() ? "UP" : "DOWN");
            body.put("checks", readiness.checks());
            response.status(readiness.ready() ? 200 : 503);
            response.type(JSON);
            return json.writeValueAsString(body);
        }));
        // OpenAPI: Prometheus metrics, internal network only, no API key (security: []).
        http.get("/metrics", guarded((request, response) -> {
            response.type(PROMETHEUS);
            return metrics.scrape();
        }));

        // Runs before Spark looks for a matching route, so it covers every /v1 route, including
        // ones added later, and unauthenticated callers can't map the API by probing paths.
        // The size check is first and looks only at Content-Length, so an oversized or chunked
        // body is never buffered (threat T16) and a refusal reveals no route.
        http.before("/v1/*", guarded((Filter) this::rejectOversizedBody));
        // No /v1 request touches the database (authentication included) until the runtime user
        // has passed the privilege check (ADR 0011).
        http.before("/v1/*", guarded((Filter) (request, response) -> {
            if (!dbUser.isOpen()) {
                throw ApiException.dependencyUnavailable();
            }
        }));
        http.before("/v1/*", guarded((Filter) (request, response) -> {
            Caller caller = authenticate(request);
            request.attribute(CALLER, caller);
            MDC.put("callerId", caller.id().toString());
        }));
        http.post("/v1/accounts", guarded((Route) this::openAccount));
        http.get("/v1/accounts/:accountId", guarded((Route) this::getAccount));
        http.get("/v1/accounts/:accountId/entries", guarded((Route) this::listEntries));
        http.post("/v1/admin/fundings", guarded((Route) this::fundAccount));
        http.post("/v1/transfers", guarded((Route) this::createTransfer));
        http.get("/v1/transfers/:transferId", guarded((Route) this::getTransfer));
        http.post("/v1/transfers/:transferId/reversal", guarded((Route) this::reverseTransfer));
        http.post("/v1/admin/reviews/:transferId", guarded((Route) this::decideReview));
        http.post("/v1/admin/accounts/:accountId/status", guarded((Route) this::changeAccountStatus));

        http.notFound((request, response) -> {
            response.type(PROBLEM_JSON);
            return write(ApiException.notFound().problem(requestId(request)));
        });
        http.exception(ApiException.class, (e, request, response) -> problem(request, response, e));
        http.exception(IdempotencyKeyReusedException.class,
                (e, request, response) -> problem(request, response, ApiException.idempotencyKeyReused()));
        http.exception(IdempotencyKeyExpiredException.class,
                (e, request, response) -> problem(request, response, ApiException.idempotencyKeyExpired(e.getMessage(), e.location())));
        http.exception(RequestInProgressException.class,
                (e, request, response) -> problem(request, response, ApiException.requestInProgress()));
        http.exception(AccountNotVisibleException.class,
                (e, request, response) -> problem(request, response, ApiException.notFound()));
        http.exception(TransferNotFoundException.class,
                (e, request, response) -> problem(request, response, ApiException.notFound()));
        http.exception(HoldSourceNotOwnedException.class,
                (e, request, response) -> problem(request, response, ApiException.invalidAccountCombination(
                        "The transfer's caller doesn't own its source account. Decline it instead.")));
        http.exception(InvalidStateTransitionException.class,
                (e, request, response) -> problem(request, response, ApiException.invalidStateTransition()));
        http.exception(AccountStateTransitionException.class,
                (e, request, response) -> problem(request, response, ApiException.accountInvalidStateTransition()));
        http.exception(AccountBalanceNotZeroException.class,
                (e, request, response) -> problem(request, response, ApiException.accountBalanceNotZero()));
        http.exception(ContentionException.class, (e, request, response) -> {
            log.warn("transaction retries exhausted", e);
            problem(request, response, ApiException.contention());
        });
        http.exception(Exception.class, (e, request, response) -> {
            if (isAcquireTimeout(e)) {
                // Hikari waited 1 s for a connection and gave up. Overload, not a bug, and nothing committed.
                log.warn("database connection unavailable");
                problem(request, response, ApiException.dependencyUnavailable());
                return;
            }
            // The client gets an id, never the exception: its message can hold SQL or data.
            String correlationId = requestId(request);
            log.error("unhandled error, correlationId={}", correlationId, e);
            problem(request, response, ApiException.internal());
        });

        http.init();
        http.awaitInitialization();

        Exception failure = startupFailure.get();
        if (failure != null) {
            stop();
            throw new IllegalStateException(
                    "HTTP server failed to start on " + bindAddress + ":" + requestedPort, failure);
        }
    }

    public int port() {
        return http.port();
    }

    /** Registered routes as "GET /v1/transfers/{id}", in OpenAPI path syntax (for the contract spec). */
    public List<String> routes() {
        return http.routes().stream()
                .filter(route -> !FILTERS.contains(route.getHttpMethod()))
                .map(route -> route.getHttpMethod().name().toUpperCase(Locale.ROOT) + " "
                        + route.getMatchUri().replaceAll(":(\\w+)", "{$1}"))
                .toList();
    }

    public void stop() {
        try {
            http.stop();
            http.awaitStop();
        } finally {
            fraud.close();
        }
    }

    /**
     * Spark's matcher catches {@code Exception}, not {@code Throwable}, so an {@code Error} would
     * reach Jetty's HTML error page, which can include a stack trace (threat T10).
     * {@code StackOverflowError}, {@code LinkageError} and {@code AssertionError} are failures of
     * this request and become the generic 500. {@code OutOfMemoryError} and every other
     * {@code VirtualMachineError} are not caught: wrapping them can hide a JVM that can no longer
     * build a response.
     */
    private static Route guarded(Route route) {
        return (request, response) -> {
            try {
                return route.handle(request, response);
            } catch (StackOverflowError | LinkageError | AssertionError e) {
                throw new IllegalStateException("error in handler", e);
            }
        };
    }

    private static Filter guarded(Filter filter) {
        return (request, response) -> {
            try {
                filter.handle(request, response);
            } catch (StackOverflowError | LinkageError | AssertionError e) {
                throw new IllegalStateException("error in handler", e);
            }
        };
    }

    /** POST only. A missing length is chunked or unbounded; a larger one is refused unread. */
    private void rejectOversizedBody(Request request, Response response) {
        if (!"POST".equals(request.requestMethod())) {
            return;
        }
        long length = request.raw().getContentLengthLong();
        if (length < 0) {
            throw ApiException.lengthRequired();
        }
        if (length > MAX_BODY_BYTES) {
            throw ApiException.contentTooLarge();
        }
    }

    private Caller authenticate(Request request) {
        Optional<String> key = BearerToken.from(request.headers("Authorization"));
        Optional<Callers.Authenticated> authenticated = key.flatMap(presented -> callers.authenticate(db, presented));
        if (authenticated.isEmpty()) {
            // Never log the header or the key, not even part of it. The raw URI keeps any
            // encoded line breaks encoded.
            log.debug("authentication failed ({}) for {} {}",
                    key.isEmpty() ? "no bearer token" : "malformed or unknown key", request.requestMethod(), request.uri());
            throw ApiException.unauthenticated();
        }
        callers.touchLastUsedIfDue(db, authenticated.get());
        return authenticated.get().caller();
    }

    private Object openAccount(Request request, Response response) {
        Caller caller = requireRole(request, CallerRole.CUSTOMER);
        List<Problem.FieldError> errors = new ArrayList<>();
        String key = idempotencyKey(request, errors);
        RequestBody body = RequestBody.parse(request.body(), OPEN_ACCOUNT_FIELDS, errors);
        Currency currency = body.currency("currency");
        if (!errors.isEmpty()) {
            throw ApiException.validation(errors);
        }
        byte[] fingerprint = RequestFingerprint.of(OPEN_ACCOUNT).add(currency.getCurrencyCode()).hash();
        Idempotency.Result result = idempotency.execute(
                new Idempotency.Request(caller.id(), OPEN_ACCOUNT, key, fingerprint),
                tx -> {
                    AccountView account = accountOpening.open(tx, caller.id(), currency, key);
                    return new Idempotency.Completed(201, write(accountBody(account)), account.id());
                });
        return respond(response, result);
    }

    private Object fundAccount(Request request, Response response) {
        Caller caller = requireRole(request, CallerRole.OPERATOR);
        List<Problem.FieldError> errors = new ArrayList<>();
        String key = idempotencyKey(request, errors);
        RequestBody body = RequestBody.parse(request.body(), FUNDING_FIELDS, errors);
        UUID accountId = body.uuid("accountId");
        Long amount = body.amountMinor("amountMinor");
        Currency currency = body.currency("currency");
        if (!errors.isEmpty()) {
            throw ApiException.validation(errors);
        }
        if (accountId.equals(SystemAccounts.FUNDING)) {
            throw ApiException.invalidAccountCombination("The SYSTEM funding account can't fund itself.");
        }
        byte[] fingerprint = RequestFingerprint.of(FUND_ACCOUNT)
                .add(accountId).add(amount).add(currency.getCurrencyCode()).hash();
        Idempotency.Result result = idempotency.execute(
                new Idempotency.Request(caller.id(), FUND_ACCOUNT, key, fingerprint),
                tx -> {
                    PostedEntry posted;
                    try {
                        posted = funding.fund(tx, accountId, TransferAmount.of(amount, currency), caller.id(), key);
                    } catch (AccountNotFoundException missing) {
                        throw ApiException.notFound();
                    } catch (AccountNotActiveException inactive) {
                        throw ApiException.accountNotActive();
                    }
                    Map<String, Object> funded = new LinkedHashMap<>();
                    funded.put("journalEntryId", posted.entryId().toString());
                    funded.put("accountId", accountId.toString());
                    funded.put("amountMinor", amount);
                    funded.put("currency", currency.getCurrencyCode());
                    funded.put("createdAt", timestamp(posted.createdAt()));
                    return new Idempotency.Completed(201, write(funded), posted.entryId());
                });
        return respond(response, result);
    }

    private Object createTransfer(Request request, Response response) {
        Caller caller = requireRole(request, CallerRole.CUSTOMER);
        List<Problem.FieldError> errors = new ArrayList<>();
        String key = idempotencyKey(request, errors);
        RequestBody body = RequestBody.parse(request.body(), TRANSFER_FIELDS, errors);
        UUID source = body.uuid("sourceAccountId");
        UUID destination = body.uuid("destinationAccountId");
        Long amount = body.amountMinor("amountMinor");
        Currency currency = body.currency("currency");
        String reference = body.optionalText("reference", MAX_REFERENCE);
        if (!errors.isEmpty()) {
            throw ApiException.validation(errors);
        }
        if (source.equals(destination)) {
            throw ApiException.invalidAccountCombination("Source and destination must be different accounts.");
        }
        byte[] fingerprint = RequestFingerprint.of(CREATE_TRANSFER)
                .add(source).add(destination).add(amount).add(currency.getCurrencyCode()).add(reference).hash();
        TransferCommand command = new TransferCommand(
                caller.id(), key, source, destination, TransferAmount.of(amount, currency), reference);
        Idempotency.Result result = executeTransfer(
                new Idempotency.Request(caller.id(), CREATE_TRANSFER, key, fingerprint), 201, false,
                tx -> transfers.create(tx, command));
        return respond(response, result);
    }

    /** Operators only (ADR 0010). A refusal writes nothing, so the key stays free for a later retry. */
    private Object reverseTransfer(Request request, Response response) {
        Caller caller = requireRole(request, CallerRole.OPERATOR);
        UUID transferId = CanonicalUuid.parse(request.params("transferId")).orElseThrow(ApiException::notFound);
        List<Problem.FieldError> errors = new ArrayList<>();
        String key = idempotencyKey(request, errors);
        // No parameters: an empty body, or {} at most. Anything else, such as an amount, is refused
        // rather than ignored, because there are no partial reversals.
        String raw = request.body();
        if (raw != null && !raw.isBlank()) {
            RequestBody.parse(raw, Set.of(), errors);
        }
        if (!errors.isEmpty()) {
            throw ApiException.validation(errors);
        }
        byte[] fingerprint = RequestFingerprint.of(REVERSE_TRANSFER).add(transferId).hash();
        Idempotency.Result result = executeTransfer(
                new Idempotency.Request(caller.id(), REVERSE_TRANSFER, key, fingerprint), 201, true,
                tx -> {
                    try {
                        return transfers.reverse(tx, transferId, caller.id());
                    } catch (InsufficientFundsException notCovered) {
                        throw ApiException.insufficientFunds();
                    } catch (AccountNotActiveException closed) {
                        throw ApiException.accountNotActive();
                    }
                });
        return respond(response, result);
    }

    /** Operators only. Approval re-checks funds and may still store DECLINED (DESIGN A5). */
    private Object decideReview(Request request, Response response) {
        Caller caller = requireRole(request, CallerRole.OPERATOR);
        UUID transferId = CanonicalUuid.parse(request.params("transferId")).orElseThrow(ApiException::notFound);
        List<Problem.FieldError> errors = new ArrayList<>();
        String key = idempotencyKey(request, errors);
        RequestBody body = RequestBody.parse(request.body(), REVIEW_FIELDS, errors);
        String decision = body.oneOf("decision", REVIEW_DECISIONS);
        String note = body.optionalText("note", MAX_REVIEW_NOTE);
        if (!errors.isEmpty()) {
            throw ApiException.validation(errors);
        }
        byte[] fingerprint = RequestFingerprint.of(REVIEW_TRANSFER).add(transferId).add(decision).add(note).hash();
        Idempotency.Result result = executeTransfer(
                new Idempotency.Request(caller.id(), REVIEW_TRANSFER, key, fingerprint), 200, true,
                tx -> transfers.review(tx, transferId, "APPROVE".equals(decision), caller.id(), note));
        return respond(response, result);
    }

    /** Operators only. The reason is stored, never logged and never put in the outbox event. */
    private Object changeAccountStatus(Request request, Response response) {
        Caller caller = requireRole(request, CallerRole.OPERATOR);
        UUID accountId = CanonicalUuid.parse(request.params("accountId")).orElseThrow(ApiException::notFound);
        List<Problem.FieldError> errors = new ArrayList<>();
        String key = idempotencyKey(request, errors);
        RequestBody body = RequestBody.parse(request.body(), ACCOUNT_STATUS_FIELDS, errors);
        String status = body.oneOf("status", ACCOUNT_STATUSES);
        String reason = body.requiredText("reason", MAX_STATUS_REASON);
        if (!errors.isEmpty()) {
            throw ApiException.validation(errors);
        }
        byte[] fingerprint = RequestFingerprint.of(CHANGE_ACCOUNT_STATUS)
                .add(accountId).add(status).add(reason).hash();
        Idempotency.Result result = idempotency.execute(
                new Idempotency.Request(caller.id(), CHANGE_ACCOUNT_STATUS, key, fingerprint),
                tx -> {
                    try {
                        AccountLifecycleService.Change changed = accountLifecycle.changeStatus(
                                tx, accountId, AccountStatus.valueOf(status), reason, caller.id());
                        return new Idempotency.Completed(200, write(statusBody(changed)), changed.accountId());
                    } catch (AccountNotFoundException missing) {
                        throw ApiException.notFound();
                    }
                });
        return respond(response, result);
    }

    /**
     * Changes a transfer under its idempotency key and counts the outcome once the transaction has
     * committed. An attempt that rolled back and a replay change nothing, so neither is counted.
     */
    private Idempotency.Result executeTransfer(
            Idempotency.Request request, int status, boolean operatorView, Function<DSLContext, Transfer> change) {
        AtomicReference<Transfer> changed = new AtomicReference<>();
        Idempotency.Result result = idempotency.execute(request, tx -> {
            Transfer transfer = change.apply(tx);
            changed.set(transfer);
            return new Idempotency.Completed(status, write(transferBody(transfer, operatorView)), transfer.id());
        });
        if (!result.replayed()) {
            Transfer transfer = changed.get();
            metrics.transfer(transfer.status().name(),
                    transfer.declineReason() == null ? null : transfer.declineReason().name());
        }
        return result;
    }

    /** The creator can read a transfer, and so can operators; anyone else gets the same 404 as an unknown id. */
    private Object getTransfer(Request request, Response response) {
        Caller caller = request.attribute(CALLER);
        UUID transferId = CanonicalUuid.parse(request.params("transferId")).orElseThrow(ApiException::notFound);
        Optional<Transfer> transfer = caller.role() == CallerRole.OPERATOR
                ? transfers.findAny(db, transferId)
                : transfers.findForCaller(db, transferId, caller.id());
        return ok(response, transferBody(transfer.orElseThrow(ApiException::notFound),
                caller.role() == CallerRole.OPERATOR));
    }

    private Object getAccount(Request request, Response response) {
        Caller caller = request.attribute(CALLER);
        AccountView account = accounts.findOwned(db, caller.id(), accountId(request))
                .orElseThrow(ApiException::notFound);
        return ok(response, accountBody(account));
    }

    private Object listEntries(Request request, Response response) {
        Caller caller = request.attribute(CALLER);
        UUID accountId = accountId(request);
        List<Problem.FieldError> errors = new ArrayList<>();
        int limit = limit(request.queryParams("limit"), errors);
        Long before = cursor(request.queryParams("cursor"), errors);
        // Parameters are checked first: the answer to a bad request mustn't depend on ownership.
        if (!errors.isEmpty()) {
            throw ApiException.validation(errors);
        }
        if (accounts.findOwned(db, caller.id(), accountId).isEmpty()) {
            throw ApiException.notFound();
        }
        // One row more than the page tells us whether another page exists.
        List<StatementLine> rows = accounts.statement(db, accountId, before, limit + 1);
        List<StatementLine> page = rows.subList(0, Math.min(limit, rows.size()));
        // Ledger reads stay off payments; one batched lookup fills transferId for this page.
        Map<UUID, UUID> transferIds = transfers.transferIdsByEntry(
                db, page.stream().map(StatementLine::journalEntryId).toList());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("items", page.stream()
                .map(line -> entryBody(line, transferIds.get(line.journalEntryId())))
                .toList());
        body.put("nextCursor", rows.size() > limit ? EntryCursor.encode(page.get(page.size() - 1).postingId()) : null);
        return ok(response, body);
    }

    private static Caller requireRole(Request request, CallerRole role) {
        Caller caller = request.attribute(CALLER);
        if (caller.role() != role) {
            throw ApiException.forbidden();
        }
        return caller;
    }

    /** A missing key has its own code; a malformed one is reported with the body's field errors. */
    private static String idempotencyKey(Request request, List<Problem.FieldError> errors) {
        String key = request.headers("Idempotency-Key");
        if (key == null) {
            throw ApiException.idempotencyKeyMissing();
        }
        if (!IDEMPOTENCY_KEY.matcher(key).matches()) {
            errors.add(new Problem.FieldError("Idempotency-Key", "must be 8 to 255 printable ASCII characters without spaces"));
        }
        return key;
    }

    /** Something that isn't a canonical UUID can't name an account: the same 404 as an unknown id. */
    private static UUID accountId(Request request) {
        return CanonicalUuid.parse(request.params("accountId")).orElseThrow(ApiException::notFound);
    }

    private static int limit(String value, List<Problem.FieldError> errors) {
        if (value == null) {
            return DEFAULT_LIMIT;
        }
        try {
            int limit = Integer.parseInt(value);
            if (limit >= 1 && limit <= MAX_LIMIT) {
                return limit;
            }
        } catch (NumberFormatException notAnInt) {
            // reported below
        }
        errors.add(new Problem.FieldError("limit", "must be an integer from 1 to " + MAX_LIMIT));
        return DEFAULT_LIMIT;
    }

    private static Long cursor(String value, List<Problem.FieldError> errors) {
        if (value == null) {
            return null;
        }
        try {
            return EntryCursor.decode(value);
        } catch (IllegalArgumentException e) {
            errors.add(new Problem.FieldError("cursor", e.getMessage()));
            return null;
        }
    }

    // Response bodies are mapped field by field: only what the contract declares leaves the server.
    private static Map<String, Object> accountBody(AccountView account) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", account.id().toString());
        body.put("currency", account.currency());
        body.put("status", account.status());
        body.put("balanceMinor", account.balanceMinor());
        body.put("createdAt", timestamp(account.createdAt()));
        return body;
    }

    private static Map<String, Object> statusBody(AccountLifecycleService.Change change) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("accountId", change.accountId().toString());
        body.put("previousStatus", change.previousStatus().name());
        body.put("status", change.status().name());
        body.put("reason", change.reason());
        body.put("updatedAt", timestamp(change.updatedAt()));
        return body;
    }

    private static Map<String, Object> entryBody(StatementLine line, UUID transferId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("journalEntryId", line.journalEntryId().toString());
        body.put("kind", line.kind().name());
        body.put("transferId", transferId == null ? null : transferId.toString());
        body.put("amountMinor", line.amountMinor());
        body.put("currency", line.currency());
        body.put("createdAt", timestamp(line.createdAt()));
        return body;
    }

    private static Map<String, Object> transferBody(Transfer transfer) {
        return transferBody(transfer, false);
    }

    private static Map<String, Object> transferBody(Transfer transfer, boolean operatorView) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", transfer.id().toString());
        body.put("status", transfer.status().name());
        body.put("declineReason", transfer.declineReason() == null ? null : transfer.declineReason().name());
        body.put("sourceAccountId", transfer.source().toString());
        body.put("destinationAccountId", transfer.destination().toString());
        body.put("amountMinor", transfer.amountMinor());
        body.put("currency", transfer.currency());
        body.put("reference", transfer.reference());
        body.put("createdAt", timestamp(transfer.createdAt()));
        if (operatorView && transfer.reviewedBy() != null) {
            body.put("reviewedBy", transfer.reviewedBy().toString());
            body.put("reviewedAt", timestamp(transfer.reviewedAt()));
            body.put("reviewDecision", transfer.reviewDecision());
            body.put("reviewNote", transfer.reviewNote());
        }
        return body;
    }

    /** RFC 3339 in UTC, for example 2026-10-30T09:15:30.123456Z. */
    private static String timestamp(OffsetDateTime time) {
        return DateTimeFormatter.ISO_INSTANT.format(time.toInstant());
    }

    private String ok(Response response, Object body) {
        response.type(JSON);
        return write(body);
    }

    /** The stored status and body, exactly as first sent; a replay says so in a header. */
    private static Object respond(Response response, Idempotency.Result result) {
        response.status(result.status());
        response.type(JSON);
        if (result.replayed()) {
            response.header("Idempotent-Replayed", "true");
        }
        return result.body();
    }

    /** Hikari's acquire timeout: the pool is exhausted, or PostgreSQL did not answer in time. */
    private static boolean isAcquireTimeout(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLTransientConnectionException) {
                return true;
            }
        }
        return false;
    }

    private void assignRequestId(Request request, Response response) {
        String requestId = RequestIds.resolve(request.headers("X-Request-Id"));
        request.attribute(REQUEST_ID, requestId);
        request.attribute(STARTED_AT, System.nanoTime());
        response.header("X-Request-Id", requestId);
        MDC.put("requestId", requestId);
        MDC.put("httpMethod", request.requestMethod());
        String route = routeLabel(request);
        MDC.put("route", route);
        request.attribute("route", route);
    }

    /**
     * No route reads a chunked body, and Jetty 9.4 can find the wrong end of one (CVE-2026-2332, not
     * fixed in a published 9.4). Closing keeps the bytes behind it from becoming a second request.
     */
    private void closeAfterChunkedBody(Request request, Response response) {
        if (request.headers("Transfer-Encoding") != null) {
            response.header("Connection", "close");
        }
    }

    private void finishRequest(Request request, Response response) {
        try {
            Long started = request.attribute(STARTED_AT);
            long nanos = started == null ? 0L : System.nanoTime() - started;
            metrics.http(request.requestMethod(), routeLabel(request), response.status(), nanos);
            log.debug("request completed");
        } finally {
            MDC.clear();
        }
    }

    private static String requestId(Request request) {
        String assigned = request.attribute(REQUEST_ID);
        if (assigned != null) {
            return assigned;
        }
        return RequestIds.resolve(request.headers("X-Request-Id"));
    }

    /** Route template for metrics: never the raw URI, which can hold account or transfer ids. */
    static String routeLabel(Request request) {
        String path = request.uri();
        if (path == null) {
            return "unmatched";
        }
        int query = path.indexOf('?');
        if (query >= 0) {
            path = path.substring(0, query);
        }
        for (String template : ROUTE_TEMPLATES) {
            if (matchesTemplate(template, path)) {
                return template;
            }
        }
        return "unmatched";
    }

    private static boolean matchesTemplate(String template, String path) {
        String[] expected = template.split("/", -1);
        String[] actual = path.split("/", -1);
        if (expected.length != actual.length) {
            return false;
        }
        for (int i = 0; i < expected.length; i++) {
            String segment = expected[i];
            if (segment.startsWith("{") && segment.endsWith("}")) {
                if (actual[i].isEmpty()) {
                    return false;
                }
            } else if (!segment.equals(actual[i])) {
                return false;
            }
        }
        return true;
    }

    private void problem(Request request, Response response, ApiException e) {
        problem(response, e, requestId(request));
    }

    private void problem(Response response, ApiException e, String correlationId) {
        response.status(e.status());
        response.type(PROBLEM_JSON);
        if (e.status() == 401) {
            response.header("WWW-Authenticate", "Bearer realm=\"payments-lab\"");
        }
        if (e.retryAfterSeconds() != null) {
            response.header("Retry-After", e.retryAfterSeconds().toString());
        }
        if (e.status() == 413) {
            // The body was not read. Closing stops Jetty from draining it (RFC 9110 §15.5.14).
            response.header("Connection", "close");
        }
        if (e.location() != null) {
            response.header("Location", e.location());
        }
        response.body(write(e.problem(correlationId)));
    }

    private String write(Object body) {
        try {
            return json.writeValueAsString(body);
        } catch (JsonProcessingException e) {
            throw new UncheckedIOException(e);
        }
    }
}
