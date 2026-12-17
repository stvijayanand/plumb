pluginManagement {
    includeBuild("build-logic")
}

plugins {
    // Lets Gradle download the Java 21 toolchain when no local JDK 21 is found.
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
    repositories {
        mavenCentral()
    }
}

rootProject.name = "plumb"

include("test-support")
include("outbox")
include("ledger")
include("psp-simulator")
include("orchestrator")
