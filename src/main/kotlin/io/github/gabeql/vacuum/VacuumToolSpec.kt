package io.github.gabeql.vacuum

import java.io.Serializable

/**
 * A fully resolved, immutable description of *which* vacuum binary a task needs.
 *
 * Instances are plain serializable values with no reference to `Project`, so they can be computed at
 * configuration time, held by a task, and replayed from the configuration cache.
 *
 * vacuum ships as a statically linked Go binary published per OS/arch as a GitHub release asset, so
 * the correct archive is selected for the host platform and downloaded on demand.
 *
 * @param urlTemplate download URL accepting `{version}`, `{os}` and `{arch}` placeholders.
 * @param archiveMember base name of the executable inside the `.tar.gz`.
 * @param platform the host platform the artifact is selected for.
 * @param sha256 optional expected hex digest of the downloaded archive. When present the download is
 *   rejected unless it matches, giving a true supply-chain pin rather than a version-string pin.
 */
data class VacuumToolSpec(
    val version: String,
    val urlTemplate: String,
    val platform: ToolPlatform,
    val archiveMember: String = DEFAULT_ARCHIVE_MEMBER,
    val sha256: String? = null,
) : Serializable {

    /** Short, stable tool name; also the first segment of the on-disk cache layout. */
    val toolName: String get() = "vacuum"

    /** The concrete download URL for this version and platform. */
    val downloadUrl: String
        get() = urlTemplate
            .replace("{version}", version)
            .replace("{os}", platform.os.goName)
            .replace("{arch}", platform.arch.goName)

    val executableName: String get() = platform.executableName(archiveMember)

    /**
     * Cache key uniquely identifying this tool build.
     *
     * Includes where the bytes came from and which digest was demanded, not just the version.
     * Without this, adding a `sha256` pin after a tool had already been cached would be a silent
     * no-op: resolution would take the fast path and hand back the earlier, never-verified binary.
     * Switching download hosts had the same problem.
     */
    val cacheKey: String
        get() {
            val source = "$downloadUrl|${sha256.orEmpty()}"
            val discriminator = Integer.toHexString(source.hashCode())
            return "$toolName/$version/${platform.id}-$discriminator"
        }

    companion object {
        private const val serialVersionUID: Long = 1L

        /** The executable's base name inside the published release archive. */
        const val DEFAULT_ARCHIVE_MEMBER: String = "vacuum"
    }
}
