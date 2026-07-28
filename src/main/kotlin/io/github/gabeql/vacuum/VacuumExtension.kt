package io.github.gabeql.vacuum

import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property

/**
 * DSL for the vacuum plugin.
 *
 * ```kotlin
 * vacuum {
 *     inputSpecs.from("src/main/openapi/api.yaml")
 *     toolVersion.set("0.30.0")
 *     minimumScore.set(50)
 *     failOnError.set(true)
 * }
 * ```
 */
interface VacuumExtension {

    /**
     * API description documents to lint.
     *
     * ```kotlin
     * inputSpecs.from("src/main/openapi/api.yaml")
     * ```
     */
    val inputSpecs: ConfigurableFileCollection

    /** Optional ruleset file. vacuum accepts its own rulesets and Spectral ones. */
    val ruleset: RegularFileProperty

    /** Pinned vacuum CLI version. Defaults to a version verified against this plugin release. */
    val toolVersion: Property<String>

    /** Whether violations fail the build. Defaults to `true`. */
    val failOnError: Property<Boolean>

    /** Severity at or above which a finding counts as a failure. Defaults to `error`. */
    val failSeverity: Property<String>

    /** Extra arguments appended verbatim to the CLI invocation. */
    val additionalArguments: ListProperty<String>

    /**
     * Minimum acceptable quality score (0-100). vacuum fails when the document scores lower.
     *
     * Defaults to vacuum's own default of `10`. Note that vacuum only enforces the threshold when
     * it is set above `10`, so the default is effectively inert — set a higher value to make the
     * score an actual gate.
     */
    val minimumScore: Property<Int>

    /**
     * Template for the release download URL.
     *
     * Supports `{version}`, `{os}` and `{arch}` placeholders. Override this to fetch the binary from
     * an internal mirror instead of GitHub.
     */
    val downloadUrlTemplate: Property<String>

    /**
     * Optional expected SHA-256 of the downloaded archive.
     *
     * Setting it upgrades the pin from "this version string" to "exactly these bytes". The digest is
     * platform-specific, so it is only useful on builds that run on a single fixed platform.
     */
    val sha256: Property<String>
}
