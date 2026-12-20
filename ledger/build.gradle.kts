// The double-entry ledger (design doc section 5), built under #59.

plugins {
    id("plumb.java-conventions")
    // LedgerInvariants, shared with the orchestrator's gate evidence (#105).
    `java-test-fixtures`
}

dependencies {
    implementation(project(":outbox"))
    implementation(libs.spring.boot.starter.jdbc)
    implementation(libs.spring.boot.starter.flyway)
    runtimeOnly(libs.flyway.database.postgresql)
    runtimeOnly(libs.postgresql)

    testImplementation(project(":outbox"))
    testImplementation(project(":test-support"))
    testImplementation(libs.spring.boot.starter.test)
    testImplementation(libs.jqwik)

    testFixturesImplementation(platform(libs.spring.boot.dependencies))
    testFixturesImplementation(libs.spring.boot.starter.jdbc)
    testFixturesImplementation(libs.spring.boot.starter.test)
}
