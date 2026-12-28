package io.paymentslab.platform

import spock.lang.Specification

/** Database traffic waits for a passed privilege check, even when PostgreSQL was down at startup (ADR 0011). */
class RuntimeDbUserGateSpec extends Specification {

    def "PostgreSQL down at startup, then back with a privileged user: the gate never opens"() {
        given: "the database is down, then comes back as the table owner"
        def results = [{ false }, { throw new IllegalStateException("refusing to serve as database user payments") }]
        def calls = 0
        def gate = new RuntimeDbUserGate({ results[Math.min(calls++, 1)]() } as RuntimeDbUserGate.Check)

        when: "startup cannot query the database"
        gate.checkAtStartup()

        then: "the process starts, but nothing may use the database"
        noExceptionThrown()
        !gate.isOpen()

        and: "after recovery the check runs again and refuses the user, for good"
        !gate.isOpen()
        !gate.isOpen()
        calls == 2
    }

    def "PostgreSQL down at startup, then back with payments_app: the gate opens once and stays open"() {
        given:
        def results = [false, false, true]
        def calls = 0
        def gate = new RuntimeDbUserGate({ results[Math.min(calls++, 2)] } as RuntimeDbUserGate.Check)

        when:
        gate.checkAtStartup()

        then:
        !gate.isOpen()
        gate.isOpen()
        gate.isOpen()
        calls == 3
    }

    def "a privileged user found at startup fails startup (denial control)"() {
        given:
        def gate = new RuntimeDbUserGate({ throw new IllegalStateException("refusing to serve as database user payments: owns journal_entries") } as RuntimeDbUserGate.Check)

        when:
        gate.checkAtStartup()

        then:
        def e = thrown(IllegalStateException)
        e.message.contains("journal_entries")
        !gate.isOpen()
    }

    def "a verified user at startup opens the gate without further checks (positive control)"() {
        given:
        def calls = 0
        def gate = new RuntimeDbUserGate({ calls++; true } as RuntimeDbUserGate.Check)

        when:
        gate.checkAtStartup()

        then:
        gate.isOpen()
        gate.isOpen()
        calls == 1
    }
}
