package io.github.gabeql.vacuum

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class ToolPlatformTest {

    @Test
    fun `maps common os and arch names onto release identifiers`() {
        assertEquals("darwin-arm64", ToolPlatform.of("Mac OS X", "aarch64").id)
        assertEquals("darwin-x86_64", ToolPlatform.of("Mac OS X", "x86_64").id)
        assertEquals("linux-x86_64", ToolPlatform.of("Linux", "amd64").id)
        assertEquals("linux-arm64", ToolPlatform.of("Linux", "aarch64").id)
        assertEquals("windows-x86_64", ToolPlatform.of("Windows 11", "amd64").id)
        assertEquals("linux-i386", ToolPlatform.of("Linux", "i686").id)
    }

    @Test
    fun `appends exe only on windows`() {
        assertEquals("vacuum.exe", ToolPlatform.of("Windows 11", "amd64").executableName("vacuum"))
        assertEquals("vacuum", ToolPlatform.of("Linux", "amd64").executableName("vacuum"))
    }

    @Test
    fun `rejects platforms with no published artifact`() {
        assertThrows(UnsupportedPlatformException::class.java) {
            ToolPlatform.of("SunOS", "sparc")
        }
        assertThrows(UnsupportedPlatformException::class.java) {
            ToolPlatform.of("Linux", "mips")
        }
    }

    @Test
    fun `current platform resolves on the host running the tests`() {
        // Guards against the test JVM reporting something the mapper cannot handle.
        val platform = ToolPlatform.current()
        assertEquals(platform, ToolPlatform.of(System.getProperty("os.name"), System.getProperty("os.arch")))
    }
}
