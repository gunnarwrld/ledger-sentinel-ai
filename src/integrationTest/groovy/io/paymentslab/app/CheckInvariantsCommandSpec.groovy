package io.paymentslab.app

import groovy.json.JsonSlurperClassic
import io.paymentslab.support.CallerFixtures
import io.paymentslab.support.TestDatabases
import spock.lang.Specification

/** {@code check-invariants} prints a trial balance, optionally as JSON, and exits 0, 1 or 2. */
class CheckInvariantsCommandSpec extends Specification {

    def "a clean database exits 0 and --json writes violations and a trial balance"() {
        given:
        def target = TestDatabases.create()
        def config = target.appConfig()
        def out = new ByteArrayOutputStream()

        when:
        def code = Main.checkInvariants(config, new PrintStream(out, true, "UTF-8"), ["--json"])
        def body = new JsonSlurperClassic().parseText(out.toString("UTF-8"))

        then:
        code == 0
        body.violations == []
        body.trialBalance instanceof List
        body.trialBalance.any { it.currency == "EUR" && it.netBalanceSumMinor == 0 }

        cleanup:
        target?.close()
    }

    def "a corrupted database exits 1 and names the violation"() {
        given:
        def target = TestDatabases.create()
        def config = target.appConfig()
        def owner = CallerFixtures.customer(target.dsl)
        def account = UUID.randomUUID()
        target.dsl.execute("INSERT INTO accounts (id, owner_id, kind, currency) VALUES (?::uuid, ?::uuid, 'CUSTOMER', 'EUR')",
                account, owner.id)
        target.dsl.execute("UPDATE accounts SET balance_minor = 1 WHERE id = ?::uuid", account)
        def out = new ByteArrayOutputStream()

        when:
        def code = Main.checkInvariants(config, new PrintStream(out, true, "UTF-8"), [])

        then:
        code == 1
        out.toString("UTF-8").readLines().any { it.startsWith("I6 ") || it.startsWith("I7 ") }

        cleanup:
        target?.close()
    }

    def "an unknown flag exits 2"() {
        given:
        def target = TestDatabases.create()
        def config = target.appConfig()
        def out = new ByteArrayOutputStream()
        def err = new ByteArrayOutputStream()

        when:
        def code = Main.checkInvariants(config, new PrintStream(out, true, "UTF-8"), ["--nope"], new PrintStream(err, true, "UTF-8"))

        then:
        code == 2

        cleanup:
        target?.close()
    }
}
