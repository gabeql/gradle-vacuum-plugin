package io.github.gabeql.vacuum

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPOutputStream

/**
 * Exercises the release acquisition path end to end against a local stub server.
 *
 * Using a stub rather than the real GitHub release keeps the test hermetic and fast, and means the
 * download, extraction, caching and checksum logic stay verifiable in a sandbox with no egress.
 */
class VacuumToolResolverTest {

    @TempDir
    lateinit var cacheRoot: File

    private lateinit var server: HttpServer
    private lateinit var archiveBytes: ByteArray
    private val requestCount = AtomicInteger()

    private val baseUrl: String get() = "http://127.0.0.1:${server.address.port}"

    @BeforeEach
    fun startServer() {
        archiveBytes = tarGz(entryName = "vacuum", content = STUB_SCRIPT)

        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            requestCount.incrementAndGet()
            if (exchange.requestURI.path.contains("missing")) {
                exchange.sendResponseHeaders(404, -1)
            } else {
                exchange.sendResponseHeaders(200, archiveBytes.size.toLong())
                exchange.responseBody.use { it.write(archiveBytes) }
            }
            exchange.close()
        }
        server.start()
    }

    @AfterEach
    fun stopServer() {
        server.stop(0)
    }

    private fun spec(
        version: String = "1.0.0",
        sha256: String? = null,
        path: String = "download/{version}/vacuum_{os}_{arch}.tar.gz",
    ) = VacuumToolSpec(
        version = version,
        urlTemplate = "$baseUrl/$path",
        platform = ToolPlatform.current(),
        sha256 = sha256,
    )

    @Test
    fun `downloads extracts and marks the binary executable`() {
        val executable = VacuumToolResolver(cacheRoot).resolve(spec())

        assertTrue(executable.isFile, "Expected the extracted binary to exist at $executable")
        assertTrue(executable.canExecute(), "Extracted binary must be executable.")
        assertEquals(STUB_SCRIPT, executable.readText())
    }

    @Test
    fun `caches across resolver instances so the download happens once`() {
        val first = VacuumToolResolver(cacheRoot).resolve(spec())
        val downloadsAfterFirst = requestCount.get()

        // A fresh resolver models a separate build invocation sharing the Gradle user home.
        val second = VacuumToolResolver(cacheRoot).resolve(spec())

        assertEquals(first, second)
        assertEquals(
            downloadsAfterFirst,
            requestCount.get(),
            "A cached tool must not be downloaded again.",
        )
    }

    @Test
    fun `different versions get independent cache entries`() {
        val one = VacuumToolResolver(cacheRoot).resolve(spec(version = "1.0.0"))
        val two = VacuumToolResolver(cacheRoot).resolve(spec(version = "2.0.0"))

        assertFalse(one.path == two.path, "Each pinned version needs its own cache entry.")
        assertTrue(one.isFile && two.isFile)
    }

    @Test
    fun `accepts a matching checksum`() {
        val executable = VacuumToolResolver(cacheRoot).resolve(spec(sha256 = digestOfArchive()))
        assertTrue(executable.isFile)
    }

    @Test
    fun `rejects a mismatched checksum and leaves no cache entry behind`() {
        val error = assertThrows<VacuumToolException> {
            VacuumToolResolver(cacheRoot).resolve(spec(sha256 = "0".repeat(64)))
        }

        assertTrue(
            error.message!!.contains("Checksum mismatch"),
            "Expected a checksum failure, got: ${error.message}",
        )
        // A failed install must not leave a partial directory that later looks like a cache hit.
        val staged = cacheRoot.walkTopDown().filter { it.name == "vacuum" && it.isFile }.toList()
        assertTrue(staged.isEmpty(), "Failed install left artifacts behind: $staged")
    }

    @Test
    fun `a checksum pin added after a cold resolve is actually verified`() {
        // The trap: resolve once with no pin, then add a `sha256`. If the pin were not part of the
        // cache key, the fast path would hand back the earlier, never-verified binary and silently
        // disable the check the user just added.
        VacuumToolResolver(cacheRoot).resolve(spec())

        val error = assertThrows<VacuumToolException> {
            VacuumToolResolver(cacheRoot).resolve(spec(sha256 = "0".repeat(64)))
        }
        assertTrue(
            error.message!!.contains("Checksum mismatch"),
            "Adding a pin must re-verify rather than reuse the cached binary. Got: ${error.message}",
        )

        // And the matching pin still resolves, from its own entry.
        assertTrue(VacuumToolResolver(cacheRoot).resolve(spec(sha256 = digestOfArchive())).isFile)
    }

    @Test
    fun `reports an actionable error instead of falling back to a system binary`() {
        val error = assertThrows<VacuumToolException> {
            VacuumToolResolver(cacheRoot).resolve(spec(path = "missing/vacuum.tar.gz"))
        }

        assertTrue(error.message!!.contains("HTTP 404"), "Expected the HTTP status, got: ${error.message}")
        assertTrue(
            error.message!!.contains("vacuum"),
            "Error should name the tool that could not be acquired.",
        )
    }

    @Test
    fun `offline mode fails when the cache is cold`() {
        val error = assertThrows<VacuumToolException> {
            VacuumToolResolver(cacheRoot).resolve(spec(), offline = true)
        }
        assertTrue(error.message!!.contains("offline"), "Got: ${error.message}")
        assertEquals(0, requestCount.get(), "Offline mode must not hit the network.")
    }

    @Test
    fun `offline mode succeeds once the cache is warm`() {
        val warm = VacuumToolResolver(cacheRoot).resolve(spec())
        val offline = VacuumToolResolver(cacheRoot).resolve(spec(), offline = true)
        assertEquals(warm, offline)
    }

    private fun digestOfArchive(): String = MessageDigest.getInstance("SHA-256")
        .digest(archiveBytes)
        .joinToString("") { "%02x".format(it) }

    /** Builds a minimal single-entry `tar.gz` in memory, matching the ustar layout. */
    private fun tarGz(entryName: String, content: String): ByteArray {
        val payload = content.toByteArray()
        val header = ByteArray(512)

        fun write(offset: Int, value: String, length: Int) {
            val bytes = value.toByteArray()
            bytes.copyInto(header, offset, 0, minOf(bytes.size, length - 1))
        }

        write(0, entryName, 100)
        write(100, "000755 ", 8)
        write(108, "000000 ", 8)
        write(116, "000000 ", 8)
        write(124, payload.size.toString(8).padStart(11, '0') + " ", 12)
        write(136, "00000000000 ", 12)
        header[156] = '0'.code.toByte()
        write(257, "ustar", 6)
        write(263, "00", 2)

        // Checksum is computed with the checksum field itself treated as spaces.
        for (i in 148 until 156) header[i] = ' '.code.toByte()
        val checksum = header.sumOf { it.toInt() and 0xFF }
        write(148, checksum.toString(8).padStart(6, '0') + "\u0000 ", 8)

        val raw = ByteArrayOutputStream()
        raw.write(header)
        raw.write(payload)
        // Pad the payload to a 512-byte boundary, then append the two terminating zero blocks.
        val padding = (512 - payload.size % 512) % 512
        raw.write(ByteArray(padding))
        raw.write(ByteArray(1024))

        val compressed = ByteArrayOutputStream()
        GZIPOutputStream(compressed).use { it.write(raw.toByteArray()) }
        return compressed.toByteArray()
    }

    private companion object {
        const val STUB_SCRIPT = "#!/bin/sh\necho vacuum\n"
    }
}
