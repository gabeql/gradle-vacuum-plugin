package io.github.gabeql.vacuum.internal

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.GZIPOutputStream

/**
 * Covers the archive-parsing edge cases that decide *which file becomes an executable*.
 *
 * These are security tests, not formatting tests: the extracted file is chmod +x'd and then run, so
 * matching the wrong entry is arbitrary code execution.
 */
class TarGzExtractorTest {

    @TempDir
    lateinit var tempDir: File

    private class Entry(
        val name: String,
        val content: String,
        val typeFlag: Char = '0',
        /** Writes the name field verbatim without a terminator, as GNU tar does after an `L` header. */
        val truncateNameField: Boolean = false,
    )

    @Test
    fun `extracts a plain entry`() {
        val archive = writeArchive(Entry("vacuum", "REAL BINARY"))
        val target = File(tempDir, "out/vacuum")

        TarGzExtractor.extractFile(archive, "vacuum", target)

        assertEquals("REAL BINARY", target.readText())
    }

    @Test
    fun `extracts an entry nested under a directory prefix`() {
        val archive = writeArchive(Entry("vacuum_0.30.0/vacuum", "REAL BINARY"))
        val target = File(tempDir, "out/vacuum")

        TarGzExtractor.extractFile(archive, "vacuum", target)

        assertEquals("REAL BINARY", target.readText())
    }

    @Test
    fun `a GNU long-name entry cannot masquerade as the requested binary`() {
        // The attack: GNU tar records a >100 byte path as an `L` metadata entry followed by a real
        // entry whose name field is TRUNCATED to 100 bytes. A reader that ignores `L` and matches on
        // the truncated field's basename can be steered onto an unrelated decoy, which then gets
        // marked executable and run.
        val longPath = "a".repeat(96) + "/decoy/payload.bin"
        val archive = writeArchive(
            Entry("././@LongLink", longPath + "\u0000", typeFlag = 'L'),
            // Name field truncated at exactly 100 bytes so its basename reads as `vacuum`.
            Entry(longPath.take(93) + "/vacuum", "DECOY PAYLOAD", truncateNameField = true),
            Entry("vacuum", "REAL BINARY"),
        )
        val target = File(tempDir, "out/vacuum")

        TarGzExtractor.extractFile(archive, "vacuum", target)

        assertEquals(
            "REAL BINARY",
            target.readText(),
            "A truncated long-name entry must not be mistaken for the requested binary.",
        )
    }

    @Test
    fun `honours the full path carried by a long-name header`() {
        val longDir = "nested/" + "d".repeat(120)
        val archive = writeArchive(
            Entry("././@LongLink", "$longDir/vacuum\u0000", typeFlag = 'L'),
            Entry("$longDir/vacuum".take(100), "REAL BINARY", truncateNameField = true),
        )
        val target = File(tempDir, "out/vacuum")

        TarGzExtractor.extractFile(archive, "vacuum", target)

        assertEquals("REAL BINARY", target.readText())
    }

    @Test
    fun `skips PAX metadata entries`() {
        val archive = writeArchive(
            Entry("PaxHeaders/vacuum", "30 mtime=1700000000.0\n", typeFlag = 'x'),
            Entry("vacuum", "REAL BINARY"),
        )
        val target = File(tempDir, "out/vacuum")

        TarGzExtractor.extractFile(archive, "vacuum", target)

        assertEquals("REAL BINARY", target.readText())
    }

    @Test
    fun `reports a missing member distinctly`() {
        val archive = writeArchive(Entry("something-else", "content"))

        assertThrows<MissingEntryException> {
            TarGzExtractor.extractFile(archive, "vacuum", File(tempDir, "out/vacuum"))
        }
    }

    @Test
    fun `reports a truncated archive distinctly from a missing member`() {
        // Truncation is a retryable download problem; conflating it with "member not found" sends
        // users hunting for a packaging change that never happened.
        val full = writeArchive(Entry("vacuum", "REAL BINARY".repeat(200)))
        val truncated = File(tempDir, "truncated.tar.gz")
        val bytes = full.readBytes()
        truncated.writeBytes(bytes.copyOf(bytes.size / 2))

        assertThrows<TruncatedArchiveException> {
            TarGzExtractor.extractFile(truncated, "vacuum", File(tempDir, "out/vacuum"))
        }
    }

    @Test
    fun `rejects an unterminated name field rather than matching a truncated path`() {
        val archive = writeArchive(
            Entry("b".repeat(93) + "/vacuum", "DECOY PAYLOAD", truncateNameField = true),
        )

        assertThrows<IllegalStateException> {
            TarGzExtractor.extractFile(archive, "vacuum", File(tempDir, "out/vacuum"))
        }
    }

    private fun writeArchive(vararg entries: Entry): File {
        val raw = ByteArrayOutputStream()
        entries.forEach { entry ->
            val payload = entry.content.toByteArray()
            raw.write(header(entry, payload.size))
            raw.write(payload)
            raw.write(ByteArray((512 - payload.size % 512) % 512))
        }
        raw.write(ByteArray(1024))

        val file = File(tempDir, "archive-${entries.hashCode()}.tar.gz")
        file.parentFile.mkdirs()
        GZIPOutputStream(file.outputStream()).use { it.write(raw.toByteArray()) }
        return file
    }

    private fun header(entry: Entry, size: Int): ByteArray {
        val header = ByteArray(512)

        fun write(offset: Int, value: String, length: Int) {
            val bytes = value.toByteArray()
            bytes.copyInto(header, offset, 0, minOf(bytes.size, length))
        }

        if (entry.truncateNameField) {
            // Fill all 100 bytes with no NUL, exactly as GNU tar leaves it after an `L` header.
            write(0, entry.name.padEnd(100, 'x').take(100), 100)
        } else {
            write(0, entry.name.take(99), 99)
        }

        write(100, "000755 ", 8)
        write(108, "000000 ", 8)
        write(116, "000000 ", 8)
        write(124, size.toString(8).padStart(11, '0') + " ", 12)
        write(136, "00000000000 ", 12)
        header[156] = entry.typeFlag.code.toByte()
        write(257, "ustar", 6)
        write(263, "00", 2)

        for (i in 148 until 156) header[i] = ' '.code.toByte()
        val checksum = header.sumOf { it.toInt() and 0xFF }
        write(148, checksum.toString(8).padStart(6, '0') + "\u0000 ", 8)
        return header
    }
}
