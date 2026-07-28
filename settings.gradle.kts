rootProject.name = "gradle-vacuum-plugin"

plugins {
    // Lets Gradle download the Java 17 toolchain when the host has no matching JDK, so the build
    // is reproducible on a fresh machine.
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.PREFER_SETTINGS)
    repositories {
        mavenCentral()
        gradlePluginPortal()
    }
}
