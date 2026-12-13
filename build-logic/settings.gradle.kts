dependencyResolutionManagement {
    repositories {
        gradlePluginPortal()
    }
    // The main build's catalog, so plugin versions live there too.
    versionCatalogs {
        create("libs") {
            from(files("../gradle/libs.versions.toml"))
        }
    }
}

rootProject.name = "build-logic"
