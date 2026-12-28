// The payment orchestrator (design doc component 1): the payment API, the payment state machine,
// PSP calls through PspGateway and the capture worker. Built from the tracer bullet #93 on.

plugins {
    id("plumb.spring-boot-application")
}

dependencies {
    implementation(project(":ledger"))
    implementation(project(":outbox"))
    implementation(libs.spring.boot.starter.webmvc)
    implementation(libs.spring.boot.starter.actuator)
    implementation(libs.spring.boot.starter.jdbc)
    // /actuator/prometheus: the latency timers' histograms, which the load test (loadtest/) reads.
    runtimeOnly(libs.micrometer.registry.prometheus)
    implementation(libs.spring.boot.starter.flyway)
    // Validates the risk service's replies, and in tests what the client sends, against schemas/risk.
    implementation(libs.json.schema.validator)
    runtimeOnly(libs.flyway.database.postgresql)
    runtimeOnly(libs.postgresql)

    testImplementation(project(":test-support"))
    // PSP A and PSP B run in the test JVM, from the simulator's plain jar.
    testImplementation(project(":psp-simulator"))
    testImplementation(libs.spring.boot.starter.test)
    // The gate evidence (#105): a jqwik property test that checks the ledger's invariants.
    testImplementation(libs.jqwik)
    testImplementation(testFixtures(project(":ledger")))
}

// The risk request and reply schemas have one home, schemas/risk at the repository root, shared with
// the risk service; the client loads them from the classpath.
tasks.processResources {
    from(layout.settingsDirectory.dir("schemas/risk")) {
        into("risk-schemas")
    }
}
