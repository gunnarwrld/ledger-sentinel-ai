package io.paymentslab.api

import spock.lang.Specification
import spock.lang.Unroll

/** Incoming X-Request-Id values are untrusted (CWE-117). Only a safe token is kept. */
class RequestIdsSpec extends Specification {

    static final String UUID_TEXT = /[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}/

    @Unroll
    def "accepts a valid id: #id"() {
        expect:
        RequestIds.resolve(id) == id

        where:
        id << [
                "abcd1234",
                "A" * 64,
                "req.id_01-OK",
                "550e8400-e29b-41d4-a716-446655440000",
        ]
    }

    @Unroll
    def "replaces #reason with a fresh UUIDv4"() {
        when:
        def resolved = RequestIds.resolve(header)

        then:
        resolved ==~ UUID_TEXT
        resolved != header

        where:
        reason              | header
        "null"              | null
        "blank"             | ""
        "whitespace"        | "        "
        "too short"         | "short"
        "too long"          | "a" * 65
        "CRLF injection"    | "abc\r\nfake"
        "a space"           | "abcd 1234"
        "quotes"            | "abcd\"1234"
        "a slash"           | "abcd/1234"
    }
}
