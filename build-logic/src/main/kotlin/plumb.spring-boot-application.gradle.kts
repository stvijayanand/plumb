// Conventions for a module that is a runnable Spring Boot application, on top
// of plumb.java-conventions. bootJar builds one executable jar,
// build/libs/<module>.jar, which the module's Dockerfile runs.

plugins {
    id("plumb.java-conventions")
    id("org.springframework.boot")
}

// Only the executable jar: no plain jar beside it to pick up by mistake.
tasks.named<Jar>("jar") {
    enabled = false
}

tasks.named<org.springframework.boot.gradle.tasks.bundling.BootJar>("bootJar") {
    archiveFileName = "${project.name}.jar"
}
