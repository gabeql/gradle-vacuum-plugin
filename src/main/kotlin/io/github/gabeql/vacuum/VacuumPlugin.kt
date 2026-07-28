package io.github.gabeql.vacuum

import org.gradle.api.Plugin
import org.gradle.api.Project
import java.io.File

/**
 * Registers the `vacuumLint` task and wires it into `check`.
 *
 * Applying the plugin is enough to get a cacheable, up-to-date-aware vacuum lint with a pinned CLI
 * version; the only thing a build must supply is which files to lint.
 *
 * Everything here runs at configuration time and resolves `Project`-derived values into plain
 * providers, so nothing leaks a `Project` reference into task state.
 */
class VacuumPlugin : Plugin<Project> {

    override fun apply(project: Project) {
        // `base` contributes the `check` lifecycle task this plugin hangs off.
        project.pluginManager.apply("base")

        val extension = project.extensions.create(EXTENSION_NAME, VacuumExtension::class.java)
        // Conventions are applied eagerly, at plugin-apply time, so the extension reports its own
        // defaults to any build logic that reads it before the lint task is realized.
        extension.toolVersion.convention(DEFAULT_TOOL_VERSION)
        extension.failOnError.convention(true)
        extension.failSeverity.convention("error")
        extension.additionalArguments.convention(emptyList<String>())
        extension.minimumScore.convention(DEFAULT_MINIMUM_SCORE)
        extension.downloadUrlTemplate.convention(DEFAULT_URL_TEMPLATE)

        // Using the Gradle user home (rather than the project `build/` directory) means the binary is
        // downloaded once per machine and survives `clean`. Captured as a plain value here so no
        // `Project` reference reaches the execution phase.
        val gradleUserHome = project.gradle.gradleUserHomeDir
        val cacheDir = project.providers.provider {
            File(gradleUserHome, VacuumToolResolver.CACHE_DIR_NAME)
        }
        val offline = project.gradle.startParameter.isOffline
        val offlineFlag = project.providers.provider { offline }

        // Detected once at configuration time and stored as a plain value, so no system-property
        // lookup happens during execution and the configuration cache stays valid.
        val hostPlatform = ToolPlatform.current()

        // Whether the build named any spec sources at all, captured lazily so it reflects the final
        // configured state. Distinguishes "no specs configured" from "configured but matched
        // nothing", which the task treats very differently.
        val specsDeclared = project.provider { !extension.inputSpecs.from.isEmpty() }

        val lint = project.tasks.register(TASK_NAME, VacuumLintTask::class.java) { task ->
            task.inputSpecs.from(extension.inputSpecs)
            task.specsConfigured.set(specsDeclared)
            task.ruleset.set(extension.ruleset)
            task.toolVersion.set(extension.toolVersion)
            task.failOnError.set(extension.failOnError)
            task.failSeverity.set(extension.failSeverity)
            task.additionalArguments.set(extension.additionalArguments)
            task.minimumScore.set(extension.minimumScore)
            task.downloadUrlTemplate.set(extension.downloadUrlTemplate)
            task.sha256.set(extension.sha256)
            task.platform.set(hostPlatform)
            task.reportFile.convention(
                project.layout.buildDirectory.file("reports/vacuum/report.txt"),
            )
            task.toolCacheDirectory.set(project.layout.dir(cacheDir))
            task.offline.set(offlineFlag)
        }

        // `check` comes from the `base` plugin (which `java-base` and `java` both apply). Hooking
        // `base` alone therefore covers every case, and doing it lazily means plugin application
        // order does not matter. That is the whole point of shipping a plugin: `./gradlew check`
        // lints the API with no extra wiring in the consuming build.
        project.pluginManager.withPlugin("base") {
            project.tasks.named("check").configure { it.dependsOn(lint) }
        }
    }

    companion object {
        const val EXTENSION_NAME: String = "vacuum"
        const val TASK_NAME: String = "vacuumLint"

        /** Pinned vacuum CLI version verified against this plugin release. */
        const val DEFAULT_TOOL_VERSION: String = "0.30.0"

        /** vacuum's own default minimum quality score. */
        const val DEFAULT_MINIMUM_SCORE: Int = 10

        /** Official GitHub release asset layout, e.g. `vacuum_0.30.0_darwin_arm64.tar.gz`. */
        const val DEFAULT_URL_TEMPLATE: String =
            "https://github.com/daveshanley/vacuum/releases/download/v{version}/" +
                "vacuum_{version}_{os}_{arch}.tar.gz"
    }
}
