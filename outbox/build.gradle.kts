// The transactional outbox every Java module writes its events through (ADR 0009),
// built under #92: the writer, which validates each payload against its JSON Schema
// (#126), and the relay that sends unpublished rows to Kafka (#125), with its purge and lag
// metric (#129).

plugins {
    id("plumb.java-conventions")
}

dependencies {
    api(libs.jackson.databind)
    implementation(libs.spring.boot.starter.jdbc)
    implementation(libs.spring.boot.starter.flyway)
    implementation(libs.json.schema.validator)
    implementation(libs.kafka.clients)
    // The relay lag gauge (#129), which an application with a MeterRegistry exports.
    implementation(libs.micrometer.core)
    runtimeOnly(libs.flyway.database.postgresql)
    runtimeOnly(libs.postgresql)

    testImplementation(project(":test-support"))
    testImplementation(libs.spring.boot.starter.test)
    // A MeterRegistry that binds the lag gauge, as in the orchestrator.
    testImplementation(libs.spring.boot.starter.actuator)
}

// The event schemas have one home, schemas/events at the repository root, where
// consumers in any language read them; the writer loads them from the classpath.
tasks.processResources {
    from(layout.settingsDirectory.dir("schemas/events")) {
        into("event-schemas")
    }
}

// EventSchemaCompatibilityTest compares each schema with its baseline, a copy of
// it as its major version was first published.
tasks.test {
    val schemas = layout.settingsDirectory.dir("schemas/events")
    val baselines = layout.projectDirectory.dir("src/test/event-schema-baselines")
    inputs.dir(schemas)
    inputs.dir(baselines)
    systemProperty("plumb.event-schemas", schemas.asFile.path)
    systemProperty("plumb.event-schema-baselines", baselines.asFile.path)
}
