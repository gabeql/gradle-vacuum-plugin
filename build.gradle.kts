plugins {
    alias(libs.plugins.kotlin.jvm)
    `java-gradle-plugin`
    `maven-publish`
    alias(libs.plugins.plugin.publish)
}

group = providers.gradleProperty("group").get()
version = providers.gradleProperty("version").get()

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(17))
    }
    // Sources and javadoc are required by the Plugin Portal and expected of anything published to a
    // Maven repository.
    withSourcesJar()
    withJavadocJar()
}

kotlin {
    compilerOptions {
        apiVersion.set(org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_2_0)
        languageVersion.set(org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_2_0)
    }
}

// Functional tests exercise the plugin through a real Gradle build via TestKit.
val functionalTest: SourceSet = sourceSets.create("functionalTest")

gradlePlugin {
    website.set("https://github.com/gabeql/gradle-vacuum-plugin")
    vcsUrl.set("https://github.com/gabeql/gradle-vacuum-plugin.git")

    plugins {
        create("vacuum") {
            id = "io.github.gabeql.vacuum"
            implementationClass = "io.github.gabeql.vacuum.VacuumPlugin"
            displayName = "vacuum OpenAPI lint"
            description = "Runs the vacuum OpenAPI linter as a cacheable, up-to-date-aware " +
                "Gradle task with a pinned CLI version."
            tags.set(listOf("openapi", "vacuum", "lint", "api"))
        }
    }
}

dependencies {
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    "functionalTestImplementation"(gradleTestKit())
    "functionalTestImplementation"(libs.junit.jupiter)
    "functionalTestRuntimeOnly"(libs.junit.platform.launcher)
}

configurations["functionalTestImplementation"].extendsFrom(configurations["implementation"])

gradlePlugin.testSourceSets(functionalTest)

tasks.test {
    useJUnitPlatform()
}

val functionalTestTask = tasks.register<Test>("functionalTest") {
    group = "verification"
    description = "Runs the plugin's Gradle TestKit functional tests."
    testClassesDirs = functionalTest.output.classesDirs
    classpath = functionalTest.runtimeClasspath
    useJUnitPlatform()

    // Lets the suite skip tests that need to download the real CLI when egress is blocked.
    systemProperty(
        "vacuum.allowNetwork",
        providers.gradleProperty("vacuum.allowNetwork").getOrElse("true"),
    )

    testLogging {
        events("passed", "failed", "skipped")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

tasks.named("check") { dependsOn(functionalTestTask) }

publishing {
    publications.withType<MavenPublication>().configureEach {
        pom {
            name.set("Gradle vacuum plugin")
            description.set(
                "Runs the vacuum OpenAPI linter as a cacheable, up-to-date-aware Gradle task " +
                    "with a pinned CLI version.",
            )
            url.set("https://github.com/gabeql/gradle-vacuum-plugin")

            licenses {
                license {
                    name.set("MIT License")
                    url.set("https://opensource.org/licenses/MIT")
                    distribution.set("repo")
                }
            }

            developers {
                developer {
                    id.set("gabeql")
                    name.set("gabeql")
                    url.set("https://github.com/gabeql")
                }
            }

            scm {
                url.set("https://github.com/gabeql/gradle-vacuum-plugin")
                connection.set(
                    "scm:git:https://github.com/gabeql/gradle-vacuum-plugin.git",
                )
                developerConnection.set(
                    "scm:git:ssh://git@github.com/gabeql/gradle-vacuum-plugin.git",
                )
            }
        }
    }

    repositories {
        // Publishable today with nothing but a GitHub token, while Plugin Portal credentials are
        // still pending. Credentials come from the environment only; nothing is ever committed.
        maven {
            name = "GitHubPackages"
            url = uri("https://maven.pkg.github.com/gabeql/gradle-vacuum-plugin")
            credentials {
                username = providers.environmentVariable("GITHUB_ACTOR").orNull
                password = providers.environmentVariable("GITHUB_TOKEN").orNull
            }
        }
    }
}
