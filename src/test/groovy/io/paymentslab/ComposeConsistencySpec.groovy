package io.paymentslab

import spock.lang.Specification

/**
 * docker-compose.yml repeats the pinned images from gradle.properties (which codegen and the
 * integration specs use). Fail the build if they drift apart.
 */
class ComposeConsistencySpec extends Specification {

    def "Compose runs the same #service image as codegen and the integration specs"() {
        given:
        def compose = new File("docker-compose.yml").text
        def properties = new Properties()
        new File("gradle.properties").withInputStream { properties.load(it) }

        expect:
        composeImage(compose, service) == properties.getProperty(property)

        and: "the digest decides which image it is, not the tag"
        properties.getProperty(property) ==~ /[a-z]+:[0-9a-z.-]+@sha256:[0-9a-f]{64}/

        where:
        service    | property
        "postgres" | "postgresImage"
        "redis"    | "redisImage"
    }

    /** The image of a service, assuming the simple layout used in docker-compose.yml. */
    private static String composeImage(String compose, String service) {
        def matcher = compose =~ /(?ms)^  ${service}:\s*\n\s+image:\s*(\S+)/
        matcher.find() ? matcher.group(1) : null
    }
}
