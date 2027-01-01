package io.paymentslab.db

import io.paymentslab.api.ApiKeys
import io.paymentslab.platform.DbRoles
import io.paymentslab.platform.Migrations
import io.paymentslab.support.CallerFixtures
import io.paymentslab.support.TestDatabase
import io.paymentslab.support.TestDatabases
import org.flywaydb.core.Flyway
import spock.lang.Shared
import spock.lang.Specification

/** V13 copies each caller's hash into api_keys so existing keys keep working. */
class ApiKeysMigrationSpec extends Specification {

    @Shared TestDatabase database = TestDatabases.createEmpty()

    def cleanupSpec() {
        database.close()
    }

    def "V13 backfills one api_keys row per caller and keeps the stored hash"() {
        given: "a V12 database with two callers"
        Flyway.configure()
                .dataSource(database.dataSource)
                .locations("classpath:db/migration")
                .placeholders([appRole: DbRoles.APP])
                .target("12")
                .load()
                .migrate()
        def db = database.dsl
        def aliceKey = CallerFixtures.newKey()
        def opsKey = CallerFixtures.newKey()
        def alice = UUID.randomUUID()
        def ops = UUID.randomUUID()
        db.execute("INSERT INTO callers (id, name, role, api_key_hash) VALUES (?::uuid, ?, 'CUSTOMER', ?)",
                alice, "alice-migrate", CallerFixtures.sha256(aliceKey))
        db.execute("INSERT INTO callers (id, name, role, api_key_hash) VALUES (?::uuid, ?, 'OPERATOR', ?)",
                ops, "ops-migrate", CallerFixtures.sha256(opsKey))

        when:
        def result = Migrations.migrate(database.dataSource)

        then:
        result.success
        db.fetchValue("SELECT count(*) FROM api_keys") == 2
        db.fetchValue("SELECT count(*) FROM callers") == 2
        db.fetchValue("SELECT key_hash FROM api_keys WHERE caller_id = ?::uuid", alice) == CallerFixtures.sha256(aliceKey)
        db.fetchValue("SELECT key_hash FROM api_keys WHERE caller_id = ?::uuid", ops) == CallerFixtures.sha256(opsKey)
        db.fetchValue("SELECT api_key_hash FROM callers WHERE id = ?::uuid", alice) == CallerFixtures.sha256(aliceKey)
        db.fetchValue("SELECT revoked_at FROM api_keys WHERE caller_id = ?::uuid", alice) == null
        db.fetchValue("SELECT expires_at FROM api_keys WHERE caller_id = ?::uuid", alice) == null
        ApiKeys.hash(aliceKey) == CallerFixtures.sha256(aliceKey)
    }
}
