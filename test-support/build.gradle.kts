// Test fixtures shared by every module's tests: a Postgres container with
// Plumb's role convention already applied, and a Kafka container.

plugins {
    id("plumb.java-conventions")
}

dependencies {
    api(libs.testcontainers.postgresql)
    api(libs.testcontainers.kafka)
    api(libs.kafka.clients)
    api(libs.spring.test)
}

// The role script has one home, infra/postgres/init, shared with Docker Compose.
tasks.processResources {
    from(layout.settingsDirectory.dir("infra/postgres/init")) {
        into("postgres/init")
    }
}
