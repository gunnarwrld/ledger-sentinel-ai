package io.paymentslab.app

import io.paymentslab.payments.IdempotencyPurge
import io.paymentslab.support.CallerFixtures
import io.paymentslab.support.TestDatabase
import io.paymentslab.support.TestDatabases
import spock.lang.Shared
import spock.lang.Specification

/**
 * The maintenance commands run with the real roles: the runtime user is {@code payments_app}, and
 * {@code purge-idempotency} connects as the migration user, because the runtime role cannot delete
 * snapshots (ADR 0011).
 */
class MaintenanceCommandsSpec extends Specification {

    @Shared TestDatabase db = TestDatabases.create()

    def cleanupSpec() {
        db?.close()
    }

    def "purge-idempotency deletes an expired snapshot under the production role configuration"() {
        given:
        def config = db.appConfig()
        def operator = CallerFixtures.operator(db.dsl)
        db.dsl.execute("""
                INSERT INTO idempotency_keys
                    (caller_id, operation, idempotency_key, request_hash, response_status, response_body, expires_at)
                VALUES (?::uuid, 'transfer.create', 'maintenance-key', ?, 201, '{}', now() - interval '1 day')""",
                operator.id, new byte[32])
        Main.withMaintenanceDb(config) { IdempotencyPurge.enable(it) }

        expect: "the runtime role is not the one doing it"
        config.dbUser() == "payments_app"
        config.dbMigrationUser() != config.dbUser()

        when:
        def deleted = Main.purgeIdempotency(config)

        then:
        deleted == 1
        db.dsl.fetchValue("SELECT count(*) FROM idempotency_keys WHERE idempotency_key = 'maintenance-key'") == 0
    }
}
