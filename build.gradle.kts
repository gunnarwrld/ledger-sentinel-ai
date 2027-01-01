plugins {
    java
    groovy
    application
}

group = "io.paymentslab"
version = "0.1.0-SNAPSHOT"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(21)
    }
}

repositories {
    mavenCentral()
}

// Testcontainers refuses a name with both a tag and a digest. The digest alone names the same image.
fun containerImage(property: String) =
    providers.gradleProperty(property).get().replace(Regex(":[^:@/]+@"), "@")

val postgresImage = containerImage("postgresImage")
val redisImage = containerImage("redisImage")
val jooqOutputDir = layout.buildDirectory.dir("generated-src/jooq")

sourceSets {
    main {
        java.srcDir(jooqOutputDir)
    }
    // Small program that turns the Flyway migrations into jOOQ classes (docs/adr/0002).
    create("codegen")
    create("integrationTest") {
        compileClasspath += sourceSets.main.get().output
        runtimeClasspath += sourceSets.main.get().output
    }
}

configurations["integrationTestImplementation"].extendsFrom(configurations.testImplementation.get())
configurations["integrationTestRuntimeOnly"].extendsFrom(configurations.testRuntimeOnly.get())

// Spark 2.9.4 bundles Jetty 9.4.48. Force every Jetty module to the newest 9.4 patch (docs/adr/0001).
configurations.configureEach {
    resolutionStrategy.eachDependency {
        if (requested.group.startsWith("org.eclipse.jetty")) {
            useVersion(libs.versions.jetty.get())
            because("Spark's bundled Jetty 9.4.48 predates published security fixes")
        }
    }
}

dependencies {
    implementation(libs.spark.core)
    implementation(libs.jooq)
    implementation(libs.flyway.core)
    implementation(libs.flyway.postgresql)
    implementation(libs.hikari)
    implementation(libs.lettuce)
    implementation(libs.jackson.databind)
    implementation(libs.slf4j.api)
    implementation(libs.micrometer.core)
    implementation(libs.micrometer.registry.prometheus)
    runtimeOnly(libs.postgresql)
    runtimeOnly(libs.logback.classic)
    runtimeOnly(libs.logstash.logback.encoder)

    "codegenImplementation"(libs.jooq.codegen)
    "codegenImplementation"(libs.flyway.core)
    "codegenImplementation"(libs.flyway.postgresql)
    "codegenImplementation"(libs.testcontainers.postgresql)
    "codegenRuntimeOnly"(libs.postgresql)
    "codegenRuntimeOnly"(libs.slf4j.simple)

    testImplementation(libs.spock.core)
    testImplementation(libs.groovy)
    testImplementation(libs.groovy.json)
    testImplementation(libs.groovy.yaml)
    testImplementation(libs.logback.classic)
    testImplementation(platform(libs.junit.bom))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")

    "integrationTestImplementation"(libs.testcontainers)
    "integrationTestImplementation"(libs.testcontainers.postgresql)
    "integrationTestImplementation"(libs.jooq)
    "integrationTestImplementation"(libs.hikari)
    "integrationTestImplementation"(libs.flyway.core)
    // LogCapture inspects log events directly (API keys must never be logged).
    "integrationTestImplementation"(libs.logback.classic)
}

val generateJooq = tasks.register<JavaExec>("generateJooq") {
    group = "build"
    description = "Applies the Flyway migrations to a throwaway PostgreSQL container and generates jOOQ classes."
    val migrations = layout.projectDirectory.dir("src/main/resources/db/migration")
    classpath = sourceSets["codegen"].runtimeClasspath
    mainClass = "io.paymentslab.codegen.JooqCodegen"
    javaLauncher = javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(21) }
    inputs.dir(migrations).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.property("postgresImage", postgresImage)
    outputs.dir(jooqOutputDir)
    argumentProviders.add(CommandLineArgumentProvider {
        listOf(migrations.asFile.absolutePath, jooqOutputDir.get().asFile.absolutePath, postgresImage)
    })
}

tasks.compileJava {
    dependsOn(generateJooq)
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    systemProperty("org.jooq.no-logo", "true")
    systemProperty("org.jooq.no-tips", "true")
    systemProperty("postgres.image", postgresImage)
    systemProperty("redis.image", redisImage)
    // Specs read these files directly (ComposeConsistencySpec, OpenApiContractSpec); declare them
    // so editing either one reruns the specs instead of reporting UP-TO-DATE.
    inputs.file("docker-compose.yml").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file("gradle.properties").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file("docs/api/openapi.yaml").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file("scripts/outbox-crash.sh").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file("src/main/resources/logback.xml").withPathSensitivity(PathSensitivity.RELATIVE)
    testLogging {
        events("passed", "skipped", "failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

val integrationTest = tasks.register<Test>("integrationTest") {
    group = "verification"
    description = "Runs integration specs against real PostgreSQL and Redis containers (needs Docker)."
    testClassesDirs = sourceSets["integrationTest"].output.classesDirs
    classpath = sourceSets["integrationTest"].runtimeClasspath
    shouldRunAfter(tasks.test)
    // LedgerModelSpec: -PmodelSeeds=17,42 replays exact seeds; -PmodelRandomSeeds=200 tries new ones.
    providers.gradleProperty("modelSeeds").orNull?.let { systemProperty("model.seeds", it) }
    providers.gradleProperty("modelRandomSeeds").orNull?.let { systemProperty("model.randomSeeds", it) }
}

// What the program ships with, in the format of a Gradle lock file, for the vulnerability scan
// (.github/workflows/dependency-scan.yml). Build and test tools are not in it.
tasks.register("runtimeDependencyList") {
    group = "verification"
    description = "Writes the resolved runtime classpath to build/dependency-scan/gradle.lockfile."
    val modules = configurations.runtimeClasspath.flatMap { it.incoming.resolutionResult.rootComponent }.map { root ->
        val seen = linkedSetOf<org.gradle.api.artifacts.component.ComponentIdentifier>()
        val open = ArrayDeque(listOf(root))
        while (open.isNotEmpty()) {
            val component = open.removeFirst()
            if (seen.add(component.id)) {
                component.dependencies
                    .filterIsInstance<org.gradle.api.artifacts.result.ResolvedDependencyResult>()
                    .forEach { open.add(it.selected) }
            }
        }
        seen.filterIsInstance<org.gradle.api.artifacts.component.ModuleComponentIdentifier>()
            .map { "${it.group}:${it.module}:${it.version}=runtimeClasspath" }
            .sorted()
    }
    val target = layout.buildDirectory.file("dependency-scan/gradle.lockfile")
    inputs.property("modules", modules)
    outputs.file(target)
    doLast {
        target.get().asFile.writeText(modules.get().joinToString("\n", postfix = "\n"))
    }
}

tasks.check {
    dependsOn(integrationTest)
}

application {
    mainClass = "io.paymentslab.app.Main"
    applicationDefaultJvmArgs = listOf("-Dorg.jooq.no-logo=true", "-Dorg.jooq.no-tips=true")
}
