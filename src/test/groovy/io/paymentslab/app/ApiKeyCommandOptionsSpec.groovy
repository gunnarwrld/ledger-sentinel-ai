package io.paymentslab.app

import spock.lang.Specification

/** Argument parsing for rotate-key, revoke-key, revoke-caller and list-keys. */
class ApiKeyCommandOptionsSpec extends Specification {

    def "rotate-key parses #args"() {
        expect:
        RotateKeyCommand.parse(args) == new RotateKeyCommand.Options(caller, graceHours)

        where:
        args                                          | caller  | graceHours
        ["--caller", "alice"]                         | "alice" | 24
        ["--grace-hours", "0", "--caller", "alice"]   | "alice" | 0
        ["--caller", "ops", "--grace-hours", "720"]   | "ops"   | 720
    }

    def "rotate-key rejects #args, saying '#hint'"() {
        when:
        RotateKeyCommand.parse(args)

        then:
        def e = thrown(IllegalArgumentException)
        e.message.contains(hint)

        where:
        args                                           | hint
        []                                             | "--caller is required"
        ["--caller"]                                   | "--caller needs a value"
        ["--caller", "alice", "--grace-hours"]         | "--grace-hours needs a value"
        ["--caller", "alice", "--grace-hours", "-1"]   | "grace-hours"
        ["--caller", "alice", "--grace-hours", "721"]  | "720"
        ["--caller", "alice", "--grace-hours", "1.5"]  | "grace-hours"
        ["--caller", "alice", "--caller", "bob"]       | "--caller given twice"
        ["--caller", "alice", "--key", "pl_test_x"]    | "unknown option --key"
    }

    def "revoke-key parses a UUID"() {
        given:
        def id = UUID.randomUUID()

        expect:
        RevokeKeyCommand.parse(["--key-id", id.toString()]) == new RevokeKeyCommand.Options(id)
    }

    def "revoke-key rejects #args, saying '#hint'"() {
        when:
        RevokeKeyCommand.parse(args)

        then:
        def e = thrown(IllegalArgumentException)
        e.message.contains(hint)

        where:
        args                         | hint
        []                           | "--key-id is required"
        ["--key-id"]                 | "--key-id needs a value"
        ["--key-id", "not-a-uuid"]   | "UUID"
        ["--key-id", UUID.randomUUID().toString(), "--key-id", UUID.randomUUID().toString()] | "given twice"
    }

    def "revoke-caller and list-keys require --caller"() {
        expect:
        RevokeCallerCommand.parse(["--caller", "alice"]).caller() == "alice"
        ListKeysCommand.parse(["--caller", "alice"]).caller() == "alice"

        when:
        RevokeCallerCommand.parse([])

        then:
        thrown(IllegalArgumentException)

        when:
        ListKeysCommand.parse(["--name", "alice"])

        then:
        thrown(IllegalArgumentException)
    }
}
