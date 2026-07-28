package io.github.gabeql.vacuum

import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Verifies the vacuum plugin against a real Gradle build.
 *
 * Tests that need to download the release binary are skipped when the sandbox blocks egress; the
 * wiring assertions (plugin applies, task exists, `check` depends on it) always run because they
 * need no network at all.
 */
class VacuumPluginFunctionalTest {

    @TempDir
    lateinit var projectDir: File

    private val networkAllowed: Boolean
        get() = System.getProperty("vacuum.allowNetwork", "true").toBoolean()

    private fun runner(vararg arguments: String): GradleRunner = GradleRunner.create()
        .withProjectDir(projectDir)
        .withPluginClasspath()
        .withArguments(*arguments, "--stacktrace")
        .forwardOutput()

    private fun writeProject(specBody: String = VALID_SPEC, extraConfig: String = "") {
        // A local build cache inside the test's own directory, so cache-reuse assertions survive
        // deleting `build/` without leaking state between tests.
        val cacheDir = projectDir.resolve("local-build-cache").invariantSeparatorsPath
        projectDir.resolve("settings.gradle.kts").writeText(
            """
            rootProject.name = "sample"
            buildCache {
                local {
                    directory = "$cacheDir"
                }
            }
            """.trimIndent() + "\n",
        )
        projectDir.resolve("build.gradle.kts").writeText(
            """
            plugins {
                id("io.github.gabeql.vacuum")
            }

            vacuum {
                inputSpecs.from("openapi.yaml")
            }
            $extraConfig
            """.trimIndent() + "\n",
        )
        projectDir.resolve("openapi.yaml").writeText(specBody)
    }

    @Test
    fun `task is registered and wired into check`() {
        writeProject()

        val result = runner("tasks", "--all").build()

        assertTrue(
            result.output.contains("vacuumLint"),
            "Expected vacuumLint to be listed among the project's tasks.",
        )

        val dryRun = runner("check", "--dry-run").build()
        assertTrue(
            dryRun.output.contains(":vacuumLint SKIPPED"),
            "Expected `check` to depend on vacuumLint. Output:\n${dryRun.output}",
        )
    }

    @Test
    fun `fails loudly when configured spec paths match nothing`() {
        // A mistyped path is the classic way to misconfigure a linter. Skipping quietly would leave
        // `check` green while verifying nothing at all, which is strictly worse than failing.
        projectDir.resolve("settings.gradle.kts").writeText("rootProject.name = \"sample\"\n")
        projectDir.resolve("build.gradle.kts").writeText(
            """
            plugins {
                id("io.github.gabeql.vacuum")
            }

            vacuum {
                inputSpecs.from("does-not-exist.yaml")
            }
            """.trimIndent() + "\n",
        )

        val result = runner("vacuumLint").buildAndFail()
        assertTrue(
            result.output.contains("nothing was linted"),
            "Expected an explicit failure for unmatched spec paths. Output:\n${result.output}",
        )
    }

    @Test
    fun `applying the plugin without configuring specs stays painless`() {
        projectDir.resolve("settings.gradle.kts").writeText("rootProject.name = \"sample\"\n")
        projectDir.resolve("build.gradle.kts").writeText(
            """
            plugins {
                id("io.github.gabeql.vacuum")
            }
            """.trimIndent() + "\n",
        )

        val result = runner("vacuumLint").build()
        assertTrue(
            result.output.contains("nothing to lint") ||
                result.task(":vacuumLint")?.outcome == TaskOutcome.NO_SOURCE,
            "Applying the plugin with no specs must not fail. Output:\n${result.output}",
        )
    }

    @Test
    fun `lints a valid spec and is up-to-date on re-run`() {
        assumeTrue(networkAllowed, "Requires network access to download the vacuum release binary.")
        writeProject()

        val first = runner("vacuumLint").build()
        assertEquals(TaskOutcome.SUCCESS, first.task(":vacuumLint")?.outcome)

        val report = projectDir.resolve("build/reports/vacuum/report.txt")
        assertTrue(report.isFile, "Expected the declared report output to exist.")

        // The core promise over a raw Exec task: unchanged inputs mean no work at all.
        val second = runner("vacuumLint").build()
        assertEquals(
            TaskOutcome.UP_TO_DATE,
            second.task(":vacuumLint")?.outcome,
            "Re-running with unchanged inputs must be UP-TO-DATE.",
        )
    }

    @Test
    fun `changing the spec invalidates the previous result`() {
        assumeTrue(networkAllowed, "Requires network access to download the vacuum release binary.")
        writeProject()

        runner("vacuumLint").build()
        projectDir.resolve("openapi.yaml").writeText(
            VALID_SPEC.replace("Sample API", "Renamed API"),
        )

        val rerun = runner("vacuumLint").build()
        assertEquals(
            TaskOutcome.SUCCESS,
            rerun.task(":vacuumLint")?.outcome,
            "Editing the spec must re-run the lint.",
        )
    }

    @Test
    fun `results are served from the build cache after the outputs are deleted`() {
        assumeTrue(networkAllowed, "Requires network access to download the vacuum release binary.")
        writeProject()

        runner("vacuumLint", "--build-cache").build()
        projectDir.resolve("build").deleteRecursively()

        // Nothing an `Exec` task can do: a wiped output directory still costs no work.
        val cached = runner("vacuumLint", "--build-cache").build()
        assertEquals(
            TaskOutcome.FROM_CACHE,
            cached.task(":vacuumLint")?.outcome,
            "Expected the lint result to come from the build cache.",
        )
    }

    @Test
    fun `mirror settings do not partition the build cache`() {
        assumeTrue(networkAllowed, "Requires network access to download the vacuum release binary.")
        writeProject()
        runner("vacuumLint", "--build-cache").build()
        projectDir.resolve("build").deleteRecursively()

        // Where the binary is fetched from is machine- and site-specific; it changes which bytes are
        // downloaded, not what the lint concludes. Pointing at a mirror must therefore still hit the
        // cache, otherwise CI and developer machines could never share results.
        writeProject(
            extraConfig = """
                vacuum {
                    downloadUrlTemplate.set(
                        "https://mirror.example.com/vacuum/{version}/{os}/{arch}.tar.gz"
                    )
                }
            """.trimIndent(),
        )

        val cached = runner("vacuumLint", "--build-cache").build()
        assertEquals(
            TaskOutcome.FROM_CACHE,
            cached.task(":vacuumLint")?.outcome,
            "Changing only the download mirror must not invalidate cached results.",
        )
    }

    @Test
    fun `changing the pinned tool version invalidates cached results`() {
        assumeTrue(networkAllowed, "Requires network access to download the vacuum release binary.")
        writeProject()
        runner("vacuumLint", "--build-cache").build()

        // The counterpart to the test above: the pinned version genuinely affects the verdict, so it
        // must be part of the cache key.
        writeProject(
            extraConfig = """
                vacuum {
                    toolVersion.set("0.29.0")
                }
            """.trimIndent(),
        )

        val rerun = runner("vacuumLint", "--build-cache").build()
        assertEquals(
            TaskOutcome.SUCCESS,
            rerun.task(":vacuumLint")?.outcome,
            "A tool version bump must re-run the lint rather than reuse a cached result.",
        )
    }

    @Test
    fun `fails the build when the spec violates the ruleset`() {
        assumeTrue(networkAllowed, "Requires network access to download the vacuum release binary.")
        writeProject(specBody = INVALID_SPEC)

        val result = runner("vacuumLint").buildAndFail()
        assertTrue(
            result.output.contains("vacuum reported violations"),
            "Expected a lint failure message. Output:\n${result.output}",
        )
    }

    @Test
    fun `an unresolvable tool version fails instead of falling back to a system binary`() {
        assumeTrue(networkAllowed, "Requires network access to attempt the download.")
        writeProject(
            extraConfig = """
                vacuum {
                    toolVersion.set("0.0.0-does-not-exist")
                }
            """.trimIndent(),
        )

        val result = runner("vacuumLint").buildAndFail()
        assertTrue(
            result.output.contains("Failed to download vacuum"),
            "Expected an explicit download failure rather than a silent PATH fallback. " +
                "Output:\n${result.output}",
        )
    }

    @Test
    fun `supports the configuration cache`() {
        assumeTrue(networkAllowed, "Requires network access to download the vacuum release binary.")
        writeProject()

        runner("vacuumLint", "--configuration-cache").build()
        val second = runner("vacuumLint", "--configuration-cache").build()

        assertTrue(
            second.output.contains("Reusing configuration cache") ||
                second.output.contains("Configuration cache entry reused"),
            "Expected the configuration cache to be reused. Output:\n${second.output}",
        )
    }

    private companion object {
        // Scores well above the default minimum and produces no error-severity findings.
        val VALID_SPEC = """
            openapi: 3.0.3
            info:
              title: Sample API
              version: 1.0.0
              description: A tiny spec used to exercise the plugin.
              contact:
                name: API Team
                url: https://example.com/support
                email: api@example.com
              license:
                name: MIT
                url: https://opensource.org/licenses/MIT
            servers:
              - url: https://api.example.com
                description: Production
            tags:
              - name: health
                description: Service health endpoints.
            paths:
              /health:
                get:
                  summary: Report service health.
                  description: Returns a simple liveness indicator.
                  operationId: getHealth
                  tags:
                    - health
                  responses:
                    '200':
                      description: The service is healthy.
                      content:
                        application/json:
                          schema:
                            type: object
                            properties:
                              status:
                                type: string
        """.trimIndent() + "\n"

        // Missing `info.version`, servers, and response descriptions: guaranteed error-severity hits.
        val INVALID_SPEC = """
            openapi: 3.0.3
            info:
              title: Broken API
            paths:
              /thing:
                get:
                  responses:
                    '200': {}
        """.trimIndent() + "\n"
    }
}
