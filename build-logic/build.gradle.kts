plugins {
    `kotlin-dsl`
}

dependencies {
    // Lets plumb.spring-boot-application apply the Spring Boot plugin.
    implementation(libs.spring.boot.gradle.plugin)
}
