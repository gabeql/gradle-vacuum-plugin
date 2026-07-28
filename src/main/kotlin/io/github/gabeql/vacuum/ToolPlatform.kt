package io.github.gabeql.vacuum

import java.io.Serializable
import java.util.Locale

/**
 * The host operating system / architecture pair used to pick a vacuum release artifact.
 *
 * Values are captured eagerly from system properties so that a resolved [ToolPlatform] is a plain
 * serializable value and can safely cross the configuration cache boundary.
 */
data class ToolPlatform(
    val os: OperatingSystem,
    val arch: Architecture,
) : Serializable {

    enum class OperatingSystem(val goName: String) {
        LINUX("linux"),
        MACOS("darwin"),
        WINDOWS("windows"),
        ;

        /** Suffix applied to executables on this OS. */
        val executableSuffix: String get() = if (this == WINDOWS) ".exe" else ""
    }

    enum class Architecture(val goName: String) {
        X86_64("x86_64"),
        ARM64("arm64"),
        I386("i386"),
    }

    /** Stable identifier used as a cache directory segment, e.g. `darwin-arm64`. */
    val id: String get() = "${os.goName}-${arch.goName}"

    fun executableName(base: String): String = base + os.executableSuffix

    companion object {
        private const val serialVersionUID: Long = 1L

        fun current(): ToolPlatform = of(
            osName = System.getProperty("os.name").orEmpty(),
            osArch = System.getProperty("os.arch").orEmpty(),
        )

        internal fun of(osName: String, osArch: String): ToolPlatform {
            val normalizedOs = osName.lowercase(Locale.ROOT)
            val os = when {
                normalizedOs.startsWith("mac") || normalizedOs.startsWith("darwin") -> OperatingSystem.MACOS
                normalizedOs.startsWith("windows") -> OperatingSystem.WINDOWS
                normalizedOs.startsWith("linux") -> OperatingSystem.LINUX
                else -> throw UnsupportedPlatformException(
                    "Unsupported operating system '$osName'. Supported: Linux, macOS, Windows.",
                )
            }

            val normalizedArch = osArch.lowercase(Locale.ROOT)
            val arch = when (normalizedArch) {
                "aarch64", "arm64" -> Architecture.ARM64
                "x86_64", "amd64", "x64" -> Architecture.X86_64
                "x86", "i386", "i486", "i586", "i686" -> Architecture.I386
                else -> throw UnsupportedPlatformException(
                    "Unsupported CPU architecture '$osArch'. Supported: x86_64, arm64, i386.",
                )
            }

            return ToolPlatform(os, arch)
        }
    }
}

/** Raised when the host platform has no corresponding published release artifact. */
class UnsupportedPlatformException(message: String) : RuntimeException(message)
