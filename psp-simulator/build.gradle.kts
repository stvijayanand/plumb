// The PSP simulator (ADR 0008, #62): a separate process that looks like a PSP
// from the outside, run as PSP A and PSP B in Docker Compose.

plugins {
    id("plumb.spring-boot-application")
}

dependencies {
    implementation(libs.spring.boot.starter.webmvc)
    implementation(libs.spring.boot.starter.actuator)

    testImplementation(libs.spring.boot.starter.test)
}

// The plain jar too (#93): the orchestrator's tests start PSP A and PSP B in their own JVM
// from it. The Dockerfile still runs the executable jar, build/libs/psp-simulator.jar.
tasks.named<Jar>("jar") {
    enabled = true
    archiveClassifier = "plain"
}
