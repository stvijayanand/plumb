// The transactional outbox every Java module writes its events through (ADR 0009),
// built under #92. No relay yet: that is a later spec.

plugins {
    id("plumb.java-conventions")
}

dependencies {
    api(libs.jackson.databind)
    implementation(libs.spring.boot.starter.jdbc)
    implementation(libs.spring.boot.starter.flyway)
    runtimeOnly(libs.flyway.database.postgresql)
    runtimeOnly(libs.postgresql)

    testImplementation(project(":test-support"))
    testImplementation(libs.spring.boot.starter.test)
}
