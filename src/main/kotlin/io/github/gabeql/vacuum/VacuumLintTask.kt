package io.github.gabeql.vacuum

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
import java.io.ByteArrayOutputStream
import javax.inject.Inject

/**
 * Lints OpenAPI documents with the vacuum CLI.
 *
 * What this buys over a hand-written `Exec` task:
 *  - **Up-to-date checks and build caching.** Inputs (spec files, ruleset, tool version, CLI flags)
 *    and the output report are declared, so an unchanged lint is skipped entirely and a previously
 *    computed report can be pulled from the build cache.
 *  - **Configuration-cache safety.** No `Project` reference survives into the execution phase; the
 *    task holds only `Property`/`FileCollection` values and an injected [ExecOperations].
 *  - **Pinned tooling.** vacuum ships as a single static Go binary published per OS/arch, so the
 *    correct release archive is downloaded for the host platform and cached. A globally installed
 *    `vacuum` is never used, and there is no fallback to `PATH`.
 */
@CacheableTask
abstract class VacuumLintTask : DefaultTask() {

    /**
     * API description documents to lint.
     *
     * Uses [PathSensitivity.RELATIVE] so that moving a checkout does not invalidate the cache.
     *
     * Deliberately **not** `@SkipWhenEmpty`: for a verification task wired into `check`, "matched no
     * files" is the signature of a mistyped path, and skipping would turn that into a silently green
     * build that lints nothing. See [specsConfigured] for how the genuinely-unconfigured case is
     * kept painless.
     */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val inputSpecs: ConfigurableFileCollection

    /**
     * Whether the build actually declared any spec sources.
     *
     * Lets the task tell "this project has no API specs, so there is nothing to do" apart from
     * "specs were configured but the path matched nothing", and fail only on the latter.
     */
    @get:Internal
    abstract val specsConfigured: Property<Boolean>

    /** Optional ruleset file. Declared as an input so editing rules re-runs the lint. */
    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val ruleset: RegularFileProperty

    /** Pinned CLI version. An input: bumping the tool must invalidate previous results. */
    @get:Input
    abstract val toolVersion: Property<String>

    /** Whether findings at or above the fail severity should fail the build. */
    @get:Input
    abstract val failOnError: Property<Boolean>

    /** Severity at which a finding is considered a failure. */
    @get:Input
    abstract val failSeverity: Property<String>

    /** Extra CLI arguments appended verbatim. An input so flag changes invalidate the cache. */
    @get:Input
    abstract val additionalArguments: ListProperty<String>

    /** Minimum acceptable quality score (0-100). */
    @get:Input
    abstract val minimumScore: Property<Int>

    /**
     * Release URL template with `{version}`, `{os}` and `{arch}` placeholders.
     *
     * [Internal]: it selects *where* the pinned binary is fetched from (GitHub or an internal
     * mirror), not *what* the lint concludes, so it must not partition the build cache.
     */
    @get:Internal
    abstract val downloadUrlTemplate: Property<String>

    /**
     * Optional expected SHA-256 of the downloaded archive.
     *
     * [Internal] for the same reason, and additionally because the digest is platform-specific:
     * fingerprinting it would break cache sharing between operating systems. It is still enforced
     * at acquisition time, which is where a supply-chain check belongs.
     */
    @get:Internal
    abstract val sha256: Property<String>

    /**
     * Host platform the binary is selected for.
     *
     * [Internal] rather than [Input]: the lint *result* depends on the spec and the pinned tool
     * version, not on which machine's binary produced it. Marking it an input would needlessly
     * partition the build cache by OS and defeat sharing between CI (Linux) and developer machines
     * (macOS).
     */
    @get:Internal
    abstract val platform: Property<ToolPlatform>

    /**
     * Machine-readable report.
     *
     * Declaring an [OutputFile] is what makes the task cacheable: without a declared output Gradle
     * has nothing to store, and the task would re-run on every build.
     */
    @get:OutputFile
    abstract val reportFile: RegularFileProperty

    /**
     * Root of the shared tool cache, normally under the Gradle user home.
     *
     * [Internal] because the cache location is machine-specific: including it as an input would
     * make build-cache entries non-portable between machines.
     */
    @get:Internal
    abstract val toolCacheDirectory: DirectoryProperty

    /** Mirrors Gradle's `--offline` flag; resolved at configuration time. */
    @get:Internal
    abstract val offline: Property<Boolean>

    @get:Inject
    protected abstract val execOperations: ExecOperations

    /**
     * The binary to acquire.
     *
     * [Internal], because the spec carries machine- and site-specific detail: the host platform, the
     * download URL template, the platform-specific digest. Those decide *where the bytes come from*,
     * not *what the lint concludes*, so fingerprinting them would partition the build cache by OS
     * and by organisation for no correctness benefit. [toolIdentity] carries the part that genuinely
     * affects the result.
     */
    @get:Internal
    val toolSpec: Provider<VacuumToolSpec>
        get() = toolVersion.map { version ->
            VacuumToolSpec(
                version = version,
                urlTemplate = downloadUrlTemplate.get(),
                platform = platform.get(),
                sha256 = sha256.orNull,
            )
        }

    /**
     * Portable identity of the pinned tool: name and version only.
     *
     * This is the input that must invalidate results, and it is identical on every machine, so a
     * report produced on CI (Linux) is reusable by a developer on macOS.
     */
    @get:Input
    protected val toolIdentity: Provider<String>
        get() = toolSpec.map { "${it.toolName}/${it.version}" }

    init {
        description = "Lints API description files with vacuum."
        group = "verification"
    }

    @TaskAction
    fun lint() {
        val report = reportFile.get().asFile
        report.parentFile?.mkdirs()
        // Clear any stale report first, so every exit path below leaves the declared @OutputFile
        // present and no run can inherit the previous run's results.
        report.writeText("")

        // `inputSpecs` may contain directories (`from("api")` is a natural thing to write), so
        // resolve to the actual files rather than discarding non-files.
        val specs = inputSpecs.asFileTree.files.filter { it.isFile }.sortedBy { it.absolutePath }
        if (specs.isEmpty()) {
            check(!specsConfigured.getOrElse(false)) {
                "No API description files matched the configured inputs, so nothing was linted. " +
                    "Check the paths given to `inputSpecs`; a lint task that silently verifies " +
                    "nothing is worse than one that fails."
            }
            logger.lifecycle("No API description files configured; nothing to lint.")
            return
        }

        val resolver = VacuumToolResolver(toolCacheDirectory.get().asFile)
        val executable = resolver.resolve(toolSpec.get(), offline = offline.getOrElse(false))

        val commandLine = mutableListOf(executable.absolutePath, "lint")
        specs.forEach { commandLine += it.absolutePath }
        ruleset.orNull?.let { commandLine += listOf("--ruleset", it.asFile.absolutePath) }
        commandLine += listOf("--fail-severity", failSeverity.get())
        commandLine += listOf("--min-score", minimumScore.get().toString())
        // Deterministic, parseable console output: no banner, no colour, no update check. The last
        // matters for reproducibility, since an update probe would otherwise vary run to run.
        commandLine += listOf("--no-banner", "--no-style", "--no-update-check", "--details")
        commandLine += additionalArguments.get()
        logger.info("Running: {}", commandLine.joinToString(" "))

        val stdout = ByteArrayOutputStream()
        val result = execOperations.exec {
            it.commandLine(commandLine)
            it.standardOutput = stdout
            it.errorOutput = stdout
            it.isIgnoreExitValue = true
        }

        val output = stdout.toString(Charsets.UTF_8.name())
        // `vacuum lint` renders its findings to the console rather than to a file (writing a file is
        // a separate `vacuum report` invocation), so the captured output is persisted here. A
        // declared @OutputFile must exist for Gradle to consider the result cacheable.
        report.writeText(output)

        // vacuum exits `1` when violations reach the fail severity and `2` when the document cannot
        // be read or parsed at all. Only the latter is a tool failure; treating it as a lint finding
        // would let a crash pass as a mere warning whenever `failOnError` is disabled.
        when (result.exitValue) {
            0 -> {
                if (output.isNotBlank()) logger.info(output.trim())
                logger.lifecycle("vacuum found no violations in ${specs.size} file(s).")
            }

            1 -> {
                if (output.isNotBlank()) logger.lifecycle(output.trim())
                val message = "${findingsMessage(output)} Report: ${report.absolutePath}"
                if (failOnError.get()) {
                    throw GradleException(message)
                }
                logger.warn("$message (failOnError is disabled)")
            }

            else -> throw GradleException(
                "vacuum failed to run (exit ${result.exitValue}): could not read or parse the " +
                    "input documents.\n" + output.trim(),
            )
        }
    }

    /**
     * vacuum fails a run for two different reasons that share exit code 1: findings at or above the
     * fail severity, and a quality score below `minimumScore`. Reporting the wrong one sends the
     * user to a setting that will not change the outcome.
     */
    private fun findingsMessage(consoleOutput: String): String =
        if (consoleOutput.contains("SCORE THRESHOLD FAILED", ignoreCase = true)) {
            "vacuum scored the document below the configured minimum of ${minimumScore.get()}. " +
                "Lower `minimumScore` or fix the reported issues; changing `failSeverity` will not " +
                "affect this."
        } else {
            "vacuum reported violations at or above severity '${failSeverity.get()}'."
        }
}
