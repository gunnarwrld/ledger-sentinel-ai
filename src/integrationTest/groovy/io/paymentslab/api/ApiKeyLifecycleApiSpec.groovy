package io.paymentslab.api

import static io.paymentslab.support.ApiClient.contentType
import static io.paymentslab.support.ApiClient.json

import io.paymentslab.app.App
import io.paymentslab.app.ListKeysCommand
import io.paymentslab.app.RevokeCallerCommand
import io.paymentslab.app.RevokeKeyCommand
import io.paymentslab.app.RotateKeyCommand
import io.paymentslab.support.ApiClient
import io.paymentslab.support.CallerFixtures
import io.paymentslab.support.ContractSchemas
import io.paymentslab.support.LedgerFixtures
import io.paymentslab.support.LogCapture
import io.paymentslab.support.TestDatabase
import io.paymentslab.support.TestDatabases
import java.nio.charset.StandardCharsets
import java.time.OffsetDateTime
import spock.lang.Shared
import spock.lang.Specification

/** Revoke, rotate with a grace window, expiry, last_used_at, and identical 401s. */
class ApiKeyLifecycleApiSpec extends Specification {

    static final Map UNAUTHENTICATED = [type: "about:blank", title: "Unauthorized", status: 401,
                                        code: "UNAUTHENTICATED", detail: "A valid API key is required."]
    static final String KEY = /pl_test_[A-Za-z0-9_-]{43}/

    @Shared TestDatabase db = TestDatabases.create()
    @Shared App app
    @Shared ApiClient api

    def setupSpec() {
        app = App.start(db.appConfig())
        api = new ApiClient(app.port())
    }

    def cleanupSpec() {
        app?.close()
        db?.close()
    }

    def "a revoked key gets the same 401 as an unknown key on the next request"() {
        given:
        def caller = CallerFixtures.customer(db.dsl)
        def account = LedgerFixtures.accountFor(db.dsl, caller.id)
        def keyId = keyIdOf(caller.id)
        def unknown = "Bearer " + CallerFixtures.newKey()

        when:
        def before = api.get("/v1/accounts/$account", caller.bearer)
        def revokeExit = revokeKey(keyId)
        def revoked = api.get("/v1/accounts/$account", caller.bearer)
        def missing = api.get("/v1/accounts/$account", unknown)

        then:
        before.statusCode() == 200
        revokeExit == 0
        sameUnauthenticated(revoked)
        sameUnauthenticated(missing)
        json(revoked).findAll { it.key != "correlationId" } == json(missing).findAll { it.key != "correlationId" }
        revoked.headers().firstValue("WWW-Authenticate") == missing.headers().firstValue("WWW-Authenticate")
    }

    def "an expired key gets the same 401 as an unknown key"() {
        given:
        def caller = CallerFixtures.customer(db.dsl)
        def account = LedgerFixtures.accountFor(db.dsl, caller.id)
        db.dsl.execute("UPDATE api_keys SET expires_at = now() - interval '1 second' WHERE caller_id = ?::uuid", caller.id)
        def unknown = "Bearer " + CallerFixtures.newKey()

        when:
        def expired = api.get("/v1/accounts/$account", caller.bearer)
        def missing = api.get("/v1/accounts/$account", unknown)

        then:
        sameUnauthenticated(expired)
        sameUnauthenticated(missing)
        json(expired).findAll { it.key != "correlationId" } == json(missing).findAll { it.key != "correlationId" }
    }

    def "rotate-key with grace 0 rejects the old key and accepts the new one"() {
        given:
        def name = "rotate-zero-${UUID.randomUUID()}".toString()
        def created = new Callers().create(db.dsl, name, CallerRole.CUSTOMER)
        def account = LedgerFixtures.accountFor(db.dsl, created.caller().id())
        def oldBearer = "Bearer ${created.apiKey()}".toString()

        when:
        def rotated = rotate(name, 0)
        def newBearer = "Bearer ${rotated.key}".toString()
        def oldResponse = api.get("/v1/accounts/$account", oldBearer)
        def newResponse = api.get("/v1/accounts/$account", newBearer)

        then:
        rotated.exit == 0
        oldResponse.statusCode() == 401
        newResponse.statusCode() == 200
        !rotated.out.contains(created.apiKey())
    }

    def "rotate-key with a grace window keeps both keys until the old one expires"() {
        given:
        def name = "rotate-grace-${UUID.randomUUID()}".toString()
        def created = new Callers().create(db.dsl, name, CallerRole.CUSTOMER)
        def account = LedgerFixtures.accountFor(db.dsl, created.caller().id())
        def oldBearer = "Bearer ${created.apiKey()}".toString()

        when:
        def rotated = rotate(name, 1)
        def newBearer = "Bearer ${rotated.key}".toString()
        def oldDuring = api.get("/v1/accounts/$account", oldBearer)
        def newDuring = api.get("/v1/accounts/$account", newBearer)
        db.dsl.execute("""UPDATE api_keys SET expires_at = now() - interval '1 second'
                          WHERE caller_id = ?::uuid AND expires_at IS NOT NULL""", created.caller().id())
        def oldAfter = api.get("/v1/accounts/$account", oldBearer)
        def newAfter = api.get("/v1/accounts/$account", newBearer)

        then:
        rotated.exit == 0
        oldDuring.statusCode() == 200
        newDuring.statusCode() == 200
        oldAfter.statusCode() == 401
        newAfter.statusCode() == 200
    }

    def "last_used_at moves forward and is written at most once a minute"() {
        given:
        def caller = CallerFixtures.customer(db.dsl)
        def account = LedgerFixtures.accountFor(db.dsl, caller.id)

        when:
        def first = api.get("/v1/accounts/$account", caller.bearer)
        def afterFirst = lastUsed(caller.id)
        def second = api.get("/v1/accounts/$account", caller.bearer)
        def afterSecond = lastUsed(caller.id)
        db.dsl.execute("UPDATE api_keys SET last_used_at = now() - interval '2 minutes' WHERE caller_id = ?::uuid", caller.id)
        def third = api.get("/v1/accounts/$account", caller.bearer)
        def afterThird = lastUsed(caller.id)

        then:
        first.statusCode() == 200
        second.statusCode() == 200
        third.statusCode() == 200
        afterFirst != null
        afterSecond == afterFirst
        afterThird.isAfter(afterFirst)
    }

    def "revoke-caller disables every key of that caller; repeating revoke-key does not move revoked_at"() {
        given:
        def name = "revoke-all-${UUID.randomUUID()}".toString()
        def created = new Callers().create(db.dsl, name, CallerRole.CUSTOMER)
        def account = LedgerFixtures.accountFor(db.dsl, created.caller().id())
        def rotated = rotate(name, 24)
        def oldId = db.dsl.fetchValue("SELECT id FROM api_keys WHERE caller_id = ?::uuid AND key_hash = ?",
                created.caller().id(), CallerFixtures.sha256(created.apiKey())) as UUID

        when:
        def first = revokeKey(oldId)
        def revokedAt = db.dsl.fetchValue("SELECT revoked_at FROM api_keys WHERE id = ?::uuid", oldId) as OffsetDateTime
        def second = revokeKey(oldId)
        def revokedAgain = db.dsl.fetchValue("SELECT revoked_at FROM api_keys WHERE id = ?::uuid", oldId) as OffsetDateTime
        def callerExit = revokeCaller(name)
        def newResponse = api.get("/v1/accounts/$account", "Bearer ${rotated.key}")

        then:
        first == 0
        second == 0
        revokedAgain == revokedAt
        callerExit == 0
        newResponse.statusCode() == 401
        db.dsl.fetchValue("SELECT count(*) FROM api_keys WHERE caller_id = ?::uuid AND revoked_at IS NULL",
                created.caller().id()) == 0
    }

    def "list-keys prints ids and timestamps, never a key or a hash"() {
        given:
        def name = "list-keys-${UUID.randomUUID()}".toString()
        def created = new Callers().create(db.dsl, name, CallerRole.OPERATOR)
        def out = new ByteArrayOutputStream()
        def err = new ByteArrayOutputStream()

        when:
        def exit = ListKeysCommand.run(db.dsl, new ListKeysCommand.Options(name),
                new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8))
        def text = out.toString(StandardCharsets.UTF_8)
        def keyId = keyIdOf(created.caller().id()).toString()

        then:
        exit == 0
        text.contains(keyId)
        !text.contains(created.apiKey())
        !(text =~ KEY)
        !text.toLowerCase().contains("hash")
    }

    def "unknown caller or key id ends with a clear message and a non-zero code"() {
        given:
        def missingId = UUID.randomUUID()

        when:
        def rotateMissing = rotate("no-such-caller", 24)
        def revokeMissing = revokeKey(missingId)
        def listMissing = listKeys("no-such-caller")

        then:
        rotateMissing.exit != 0
        rotateMissing.err.toLowerCase().contains("no-such-caller") || rotateMissing.err.contains("unknown")
        revokeMissing != 0
        listMissing.exit != 0
    }

    def "rotate, revoke and list never write a key to the log"() {
        given:
        def name = "log-keys-${UUID.randomUUID()}".toString()
        def created = new Callers().create(db.dsl, name, CallerRole.CUSTOMER)
        def logs = new LogCapture("io.paymentslab")

        when:
        def rotated = rotate(name, 1)
        listKeys(name)
        revokeCaller(name)

        then:
        rotated.exit == 0
        logs.text().contains(name)
        !logs.text().contains(created.apiKey())
        !logs.text().contains(rotated.key)

        cleanup:
        logs.close()
    }

    def "two concurrent rotations leave exactly one key without an expiry"() {
        given:
        def name = "rotate-race-${UUID.randomUUID()}".toString()
        new Callers().create(db.dsl, name, CallerRole.CUSTOMER)
        def results = Collections.synchronizedList([])

        when:
        def threads = (1..2).collect {
            Thread.start {
                results << rotate(name, 24)
            }
        }
        threads.each { it.join() }
        def unbounded = db.dsl.fetchValue("""
                SELECT count(*) FROM api_keys k
                JOIN callers c ON c.id = k.caller_id
                WHERE c.name = ? AND k.revoked_at IS NULL AND k.expires_at IS NULL""", name)
        def keys = db.dsl.fetchValue("""
                SELECT count(*) FROM api_keys k
                JOIN callers c ON c.id = k.caller_id
                WHERE c.name = ?""", name)

        then:
        results.size() == 2
        results.every { it.exit == 0 }
        keys == 3
        unbounded == 1
    }

    private UUID keyIdOf(UUID callerId) {
        db.dsl.fetchValue("SELECT id FROM api_keys WHERE caller_id = ?::uuid", callerId) as UUID
    }

    private OffsetDateTime lastUsed(UUID callerId) {
        db.dsl.fetchValue("SELECT last_used_at FROM api_keys WHERE caller_id = ?::uuid", callerId) as OffsetDateTime
    }

    private Map rotate(String caller, int graceHours) {
        def out = new ByteArrayOutputStream()
        def err = new ByteArrayOutputStream()
        def exit = RotateKeyCommand.run(db.dsl, new RotateKeyCommand.Options(caller, graceHours),
                new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8))
        def text = out.toString(StandardCharsets.UTF_8)
        def keys = (text =~ KEY).collect { it as String }
        [exit: exit, out: text, err: err.toString(StandardCharsets.UTF_8), key: keys ? keys[0] : null]
    }

    private int revokeKey(UUID keyId) {
        def out = new ByteArrayOutputStream()
        def err = new ByteArrayOutputStream()
        RevokeKeyCommand.run(db.dsl, new RevokeKeyCommand.Options(keyId),
                new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8))
    }

    private int revokeCaller(String name) {
        def out = new ByteArrayOutputStream()
        def err = new ByteArrayOutputStream()
        RevokeCallerCommand.run(db.dsl, new RevokeCallerCommand.Options(name),
                new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8))
    }

    private Map listKeys(String name) {
        def out = new ByteArrayOutputStream()
        def err = new ByteArrayOutputStream()
        def exit = ListKeysCommand.run(db.dsl, new ListKeysCommand.Options(name),
                new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8))
        [exit: exit, out: out.toString(StandardCharsets.UTF_8), err: err.toString(StandardCharsets.UTF_8)]
    }

    private static void sameUnauthenticated(def response) {
        assert response.statusCode() == 401
        assert contentType(response).startsWith("application/problem+json")
        assert response.headers().firstValue("WWW-Authenticate").orElse(null) == 'Bearer realm="payments-lab"'
        assert json(response).findAll { it.key != "correlationId" } == UNAUTHENTICATED
        assert ContractSchemas.violations(json(response), "Problem") == []
    }
}
