package io.paymentslab.platform

import spock.lang.Specification

/** Production logs are JSON on stderr so create-caller can keep stdout for the key (T24). */
class LogbackJsonSpec extends Specification {

    def "logback writes JSON to stderr and keeps the request MDC fields"() {
        given:
        def xml = new File("src/main/resources/logback.xml").getText("UTF-8")

        expect:
        xml.contains("System.err")
        xml.contains("LoggingEventCompositeJsonEncoder")
        xml.contains("requestId") || xml.contains("<mdc")
        xml.contains("<mdc")
        !xml.contains("PatternLayout")
    }
}
