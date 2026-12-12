// Shared conventions for every Java module in Plumb. A module applies this
// plugin and declares only its own dependencies.

import org.gradle.api.tasks.testing.logging.TestExceptionFormat

plugins {
    `java-library`
}

val libs = the<VersionCatalogsExtension>().named("libs")

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(21)
    }
}

dependencies {
    // The Spring Boot BOM pins Flyway, JUnit, Testcontainers and the Postgres driver.
    val springBootBom = platform(libs.findLibrary("spring-boot-dependencies").get())
    implementation(springBootBom)
    annotationProcessor(springBootBom)

    testRuntimeOnly(libs.findLibrary("junit-platform-launcher").get())
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.compilerArgs.addAll(listOf("-parameters", "-Xlint:all", "-Werror"))
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    testLogging {
        events("failed", "skipped")
        exceptionFormat = TestExceptionFormat.FULL
    }
}
