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
    implementation(libs.spring.boot.starter.flyway)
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
