package io.github.gabeql.vacuum

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class VacuumToolSpecTest {

    private val darwinArm = ToolPlatform.of("Mac OS X", "aarch64")

    private fun spec(version: String, platform: ToolPlatform = darwinArm) = VacuumToolSpec(
        version = version,
        urlTemplate = "https://example.com/v{version}/vacuum_{version}_{os}_{arch}.tar.gz",
        platform = platform,
    )

    @Test
    fun `expands every placeholder in the download url`() {
        assertEquals(
            "https://example.com/v0.30.0/vacuum_0.30.0_darwin_arm64.tar.gz",
            spec("0.30.0").downloadUrl,
        )
    }

    @Test
    fun `cache key separates versions and platforms`() {
        assertTrue(
            spec("0.30.0").cacheKey.startsWith("vacuum/0.30.0/darwin-arm64"),
            "Cache key should stay human-readable: ${spec("0.30.0").cacheKey}",
        )

        // A different version or platform must never reuse another's cache entry.
        assertNotEquals(spec("0.30.0").cacheKey, spec("0.29.0").cacheKey)
        assertNotEquals(
            spec("0.30.0").cacheKey,
            spec("0.30.0", ToolPlatform.of("Linux", "amd64")).cacheKey,
        )
    }

    @Test
    fun `cache key distinguishes a checksum pin from an unverified download`() {
        // Otherwise adding a `sha256` after a cold resolve would silently reuse the binary that was
        // never verified, quietly disabling the check the user just added.
        assertNotEquals(
            spec("0.30.0").cacheKey,
            spec("0.30.0").copy(sha256 = "a".repeat(64)).cacheKey,
        )
    }

    @Test
    fun `cache key distinguishes download sources`() {
        assertNotEquals(
            spec("0.30.0").cacheKey,
            spec("0.30.0").copy(urlTemplate = "https://mirror.example.com/{version}.tar.gz").cacheKey,
        )
    }

    @Test
    fun `appends the platform executable suffix`() {
        assertEquals("vacuum", spec("0.30.0").executableName)
        assertEquals(
            "vacuum.exe",
            spec("0.30.0", ToolPlatform.of("Windows 11", "amd64")).executableName,
        )
    }

    @Test
    fun `specs are value types so they compare structurally as task state`() {
        // Gradle fingerprints values by equality; identity-based equals would defeat up-to-date
        // checks and configuration-cache reuse entirely.
        assertEquals(spec("0.30.0"), spec("0.30.0"))
        assertEquals(spec("0.30.0").hashCode(), spec("0.30.0").hashCode())
    }
}
