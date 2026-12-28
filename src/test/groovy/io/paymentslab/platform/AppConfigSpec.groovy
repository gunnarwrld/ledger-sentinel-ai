package io.paymentslab.platform

import spock.lang.Specification

class AppConfigSpec extends Specification {

    def "defaults suit local development: loopback only, Compose ports"() {
        when:
        def config = AppConfig.fromEnv([:])

        then:
        config.httpBindAddress() == "127.0.0.1"
        config.httpPort() == 8080
        config.dbUrl() == "jdbc:postgresql://localhost:55432/payments"
        config.dbUser() == "payments_app"
        config.dbPassword() == "payments-app-local-only"
        config.dbMigrationUser() == "payments_app"
        config.dbMigrationPassword() == "payments-app-local-only"
        !config.allowPrivilegedDbUser()
        config.dbPoolSize() == 10
        config.redisUrl() == "redis://localhost:56379"
    }

    def "environment variables override the defaults"() {
        when:
        def config = AppConfig.fromEnv([
                HTTP_BIND_ADDRESS: "10.0.0.5", HTTP_PORT: "9090",
                DB_URL: "jdbc:postgresql://db:5432/p", DB_USER: "u", DB_PASSWORD: "p", DB_POOL_SIZE: "20",
                REDIS_URL: "redis://cache:6379"])

        then:
        config.httpBindAddress() == "10.0.0.5"
        config.httpPort() == 9090
        config.dbUrl() == "jdbc:postgresql://db:5432/p"
        config.dbUser() == "u"
        config.dbPassword() == "p"
        config.dbMigrationUser() == "u"
        config.dbMigrationPassword() == "p"
        config.dbPoolSize() == 20
        config.redisUrl() == "redis://cache:6379"
    }

    def "blank values fall back to the defaults"() {
        when:
        def config = AppConfig.fromEnv([HTTP_BIND_ADDRESS: "  ", HTTP_PORT: "", DB_URL: ""])

        then:
        config.httpBindAddress() == "127.0.0.1"
        config.httpPort() == 8080
        config.dbUrl() == "jdbc:postgresql://localhost:55432/payments"
    }

    def "rejects #name=#value and names the variable"() {
        when:
        AppConfig.fromEnv([(name): value])

        then:
        def e = thrown(IllegalArgumentException)
        e.message.contains(name)

        where:
        name           | value
        "HTTP_PORT"    | "eighty"
        "HTTP_PORT"    | "-1"
        "HTTP_PORT"    | "65536"
        "DB_POOL_SIZE" | "lots"
        "DB_POOL_SIZE" | "0"
        "DB_POOL_SIZE" | "101"
    }

    def "migration credentials override the runtime user, and a blank falls back"() {
        when:
        def set = AppConfig.fromEnv([
                DB_USER: "payments_app", DB_PASSWORD: "app-secret",
                DB_MIGRATION_USER: "payments", DB_MIGRATION_PASSWORD: "owner-secret"])
        def blank = AppConfig.fromEnv([
                DB_USER: "runtime", DB_PASSWORD: "rp",
                DB_MIGRATION_USER: "  ", DB_MIGRATION_PASSWORD: ""])

        then:
        set.dbMigrationUser() == "payments"
        set.dbMigrationPassword() == "owner-secret"
        set.dbUser() == "payments_app"
        blank.dbMigrationUser() == "runtime"
        blank.dbMigrationPassword() == "rp"
    }

    def "ALLOW_PRIVILEGED_DB_USER is true only for the word true"() {
        expect:
        AppConfig.fromEnv([ALLOW_PRIVILEGED_DB_USER: "true"]).allowPrivilegedDbUser()
        AppConfig.fromEnv([ALLOW_PRIVILEGED_DB_USER: "TRUE"]).allowPrivilegedDbUser()
        !AppConfig.fromEnv([ALLOW_PRIVILEGED_DB_USER: "false"]).allowPrivilegedDbUser()
        !AppConfig.fromEnv([ALLOW_PRIVILEGED_DB_USER: "yes"]).allowPrivilegedDbUser()
        !AppConfig.fromEnv([:]).allowPrivilegedDbUser()
    }

    def "OUTBOX_RELAY_ENABLED is on unless it is the word false; the 10-argument constructor leaves it off"() {
        expect:
        AppConfig.fromEnv([:]).outboxRelayEnabled()
        AppConfig.fromEnv([OUTBOX_RELAY_ENABLED: "true"]).outboxRelayEnabled()
        AppConfig.fromEnv([OUTBOX_RELAY_ENABLED: " "]).outboxRelayEnabled()
        !AppConfig.fromEnv([OUTBOX_RELAY_ENABLED: "false"]).outboxRelayEnabled()
        !AppConfig.fromEnv([OUTBOX_RELAY_ENABLED: "FALSE"]).outboxRelayEnabled()
        !new AppConfig("127.0.0.1", 0, "jdbc:x", "u", "p", 1, "redis://x", "u", "p", false).outboxRelayEnabled()
        AppConfig.fromEnv([:]).toString().contains("outboxRelayEnabled=true")
    }

    def "toString never reveals the database password"() {
        when:
        def text = AppConfig.fromEnv([DB_PASSWORD: "s3cret-value", DB_MIGRATION_PASSWORD: "owner-secret"]).toString()

        then:
        !text.contains("s3cret-value")
        !text.contains("owner-secret")
        text.contains("dbPassword=***")
        text.contains("dbMigrationPassword=***")
    }
}
