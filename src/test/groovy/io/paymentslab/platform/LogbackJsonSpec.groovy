package io.paymentslab.platform

import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.joran.JoranConfigurator
import ch.qos.logback.core.ConsoleAppender
import groovy.json.JsonSlurper
import org.slf4j.Logger
import org.slf4j.MDC
import spock.lang.Specification

/** Production logs are JSON on stderr so create-caller can keep stdout for the key (T24). */
class LogbackJsonSpec extends Specification {

    LoggerContext context = new LoggerContext()

    def setup() {
        context.setMDCAdapter(MDC.MDCAdapter)
        def configurator = new JoranConfigurator()
        configurator.context = context
        configurator.doConfigure(new File("src/main/resources/logback.xml"))
    }

    def cleanup() {
        MDC.clear()
        context.stop()
    }

    def "an event is one line of JSON on stderr with the request fields and the stack trace"() {
        given:
        def appender = context.getLogger(Logger.ROOT_LOGGER_NAME).getAppender("CONSOLE") as ConsoleAppender
        def written = new ByteArrayOutputStream()
        MDC.put("requestId", "client-req-22")
        MDC.put("callerId", "caller-1")
        MDC.put("httpMethod", "GET")
        MDC.put("route", "/v1/accounts/{accountId}")

        when: "the message itself tries to start a second entry"
        appender.outputStream = written
        context.getLogger("io.paymentslab.Spec").warn("first\r\n{\"level\":\"INFO\"}", new IllegalStateException("boom"))
        def lines = written.toString("UTF-8").readLines()
        def entry = new JsonSlurper().parseText(lines[0])

        then:
        appender.target == "System.err"
        lines.size() == 1
        entry.level == "WARN"
        entry.logger == "io.paymentslab.Spec"
        entry.message == "first\r\n{\"level\":\"INFO\"}"
        entry.timestamp && entry.thread
        entry.stack_trace.contains("IllegalStateException: boom")
        entry.requestId == "client-req-22"
        entry.callerId == "caller-1"
        entry.httpMethod == "GET"
        entry.route == "/v1/accounts/{accountId}"
    }
}
