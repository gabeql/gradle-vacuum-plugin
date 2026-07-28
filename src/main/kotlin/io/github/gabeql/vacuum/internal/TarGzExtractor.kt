package io.github.gabeql.vacuum.internal

import java.io.BufferedInputStream
import java.io.EOFException
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.ZipException

/**
 * Minimal `tar.gz` reader able to pull a single member out of an archive.
 *
 * A hand-rolled reader is used deliberately: it keeps the plugin classpath free of extra runtime
 * dependencies (which would otherwise leak into every consuming build's classloader) and it lets us
 * apply the executable bit ourselves rather than relying on the archive's recorded file mode.
 *
 * Because the extracted file is then marked executable and run, entry-name handling is treated as a
 * security boundary rather than a formatting detail:
 *  - GNU `L` (`@LongLink`) headers are honoured, so a name longer than 100 bytes is compared in full.
 *    Ignoring them would mean matching against a **truncated** name, letting an unrelated deep member
 *    masquerade as the requested binary.
 *  - A `name` field that fills all 100 bytes without a terminator is rejected rather than silently
 *    treated as a complete name.
 *  - PAX (`x`/`g`) and other metadata entries are skipped instead of being mistaken for file content.
 */
internal object TarGzExtractor {

    private const val BLOCK_SIZE = 512
    private const val NAME_OFFSET = 0
    private const val NAME_LENGTH = 100
    private const val SIZE_OFFSET = 124
    private const val SIZE_LENGTH = 12
    private const val TYPE_FLAG_OFFSET = 156
    private const val PREFIX_OFFSET = 345
    private const val PREFIX_LENGTH = 155

    private const val TYPE_REGULAR = '0'
    private const val TYPE_REGULAR_ALT = '\u0000'
    private const val TYPE_LONG_NAME = 'L'
    private const val TYPE_LONG_LINK = 'K'
    private const val TYPE_PAX_LOCAL = 'x'
    private const val TYPE_PAX_GLOBAL = 'g'

    /** Upper bound on a long-name payload; far above any real path, low enough to bound allocation. */
    private const val MAX_LONG_NAME_BYTES = 1 shl 16

    /**
     * Extracts the first regular file whose base name equals [memberName] into [target].
     *
     * @throws MissingEntryException when the archive contains no such member.
     * @throws TruncatedArchiveException when the archive ends mid-entry.
     */
    fun extractFile(archive: File, memberName: String, target: File) {
        archive.inputStream().use { raw ->
            GZIPInputStream(BufferedInputStream(raw)).use { gzip ->
                val found = try {
                    copyMember(gzip, memberName, target)
                } catch (e: EOFException) {
                    // A half-downloaded archive usually fails inside the gzip layer, before any tar
                    // header is read. Same user-facing problem, so report it the same way.
                    throw TruncatedArchiveException(
                        "Archive '${archive.name}' ended unexpectedly and is incomplete.",
                        e,
                    )
                } catch (e: ZipException) {
                    throw TruncatedArchiveException(
                        "Archive '${archive.name}' is not a readable gzip stream: ${e.message}",
                        e,
                    )
                }

                if (!found) {
                    throw MissingEntryException(
                        "Archive '${archive.name}' does not contain an entry named '$memberName'.",
                    )
                }
            }
        }
    }

    private fun copyMember(input: InputStream, memberName: String, target: File): Boolean {
        val header = ByteArray(BLOCK_SIZE)
        // Set by a preceding GNU `L` header; overrides the truncated name of the next entry.
        var pendingLongName: String? = null

        while (true) {
            if (!input.readFully(header)) return false
            // A zero block marks the end of the archive.
            if (header.all { it.toInt() == 0 }) return false

            val size = header.readOctalOrBase256(SIZE_OFFSET, SIZE_LENGTH)
            val typeFlag = header[TYPE_FLAG_OFFSET].toInt().toChar()

            when (typeFlag) {
                TYPE_LONG_NAME, TYPE_LONG_LINK -> {
                    check(size in 0..MAX_LONG_NAME_BYTES) {
                        "Refusing to read a $size byte long-name header from the archive."
                    }
                    val payload = input.readPayload(size)
                    val name = String(payload, Charsets.UTF_8).trimEnd('\u0000')
                    // `K` describes a link target, not the entry name; only `L` renames the entry.
                    if (typeFlag == TYPE_LONG_NAME) pendingLongName = name
                    continue
                }

                TYPE_PAX_LOCAL, TYPE_PAX_GLOBAL -> {
                    // Extended attributes; irrelevant here, and must not be matched as file content.
                    input.skipExactly(size.roundUpToBlock())
                    continue
                }
            }

            val name = pendingLongName ?: header.readEntryName()
            pendingLongName = null

            val isRegularFile = typeFlag == TYPE_REGULAR || typeFlag == TYPE_REGULAR_ALT
            if (isRegularFile && name.substringAfterLast('/') == memberName) {
                target.parentFile?.mkdirs()
                target.outputStream().use { output -> input.copyExactly(output, size) }
                return true
            }

            input.skipExactly(size.roundUpToBlock())
        }
    }

    /**
     * Reads the ustar `prefix` + `name` pair.
     *
     * Rejects an unterminated 100-byte name: that is exactly the shape a GNU long-name entry leaves
     * behind, and accepting it would mean comparing against a truncated path.
     */
    private fun ByteArray.readEntryName(): String {
        val nameTerminated = (NAME_OFFSET until NAME_OFFSET + NAME_LENGTH).any { this[it].toInt() == 0 }
        check(nameTerminated) {
            "Archive entry has an unterminated 100-byte name field, which cannot be matched " +
                "unambiguously. Refusing to extract."
        }

        val name = readString(NAME_OFFSET, NAME_LENGTH)
        val prefix = readString(PREFIX_OFFSET, PREFIX_LENGTH)
        return if (prefix.isEmpty()) name else "$prefix/$name"
    }

    private fun Long.roundUpToBlock(): Long {
        val remainder = this % BLOCK_SIZE
        return if (remainder == 0L) this else this + (BLOCK_SIZE - remainder)
    }

    private fun ByteArray.readString(offset: Int, length: Int): String {
        var end = offset
        val limit = offset + length
        while (end < limit && this[end].toInt() != 0) end++
        return String(this, offset, end - offset, Charsets.UTF_8).trim()
    }

    /**
     * Reads a numeric header field.
     *
     * Sizes are normally ASCII octal, but GNU tar and star switch to big-endian base-256 (flagged by
     * the high bit of the first byte) for values that do not fit. Parsing that as octal would throw a
     * raw [NumberFormatException] and escape this class's exception contract.
     */
    private fun ByteArray.readOctalOrBase256(offset: Int, length: Int): Long {
        if (this[offset].toInt() and 0x80 != 0) {
            var value = (this[offset].toInt() and 0x7F).toLong()
            for (i in offset + 1 until offset + length) {
                value = (value shl 8) or (this[i].toInt() and 0xFF).toLong()
            }
            return value
        }

        val text = readString(offset, length).trim { it == ' ' || it == '\u0000' }
        if (text.isEmpty()) return 0L
        return text.toLongOrNull(radix = 8)
            ?: throw MalformedArchiveException("Malformed numeric header field '$text' in archive.")
    }

    private fun InputStream.readPayload(size: Long): ByteArray {
        val payload = ByteArray(size.toInt())
        if (!readFully(payload)) {
            throw TruncatedArchiveException("Unexpected end of archive while reading entry metadata.")
        }
        skipExactly(size.roundUpToBlock() - size)
        return payload
    }

    private fun InputStream.readFully(buffer: ByteArray): Boolean {
        var read = 0
        while (read < buffer.size) {
            val count = read(buffer, read, buffer.size - read)
            if (count < 0) return false
            read += count
        }
        return true
    }

    private fun InputStream.copyExactly(output: OutputStream, size: Long) {
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var remaining = size
        while (remaining > 0) {
            val toRead = minOf(remaining, buffer.size.toLong()).toInt()
            val count = read(buffer, 0, toRead)
            if (count < 0) {
                throw TruncatedArchiveException("Unexpected end of archive while reading entry data.")
            }
            output.write(buffer, 0, count)
            remaining -= count
        }
        // Discard the zero padding that follows the entry payload.
        skipExactly(size.roundUpToBlock() - size)
    }

    private fun InputStream.skipExactly(count: Long) {
        var remaining = count
        val scratch = ByteArray(DEFAULT_BUFFER_SIZE)
        while (remaining > 0) {
            val skipped = skip(remaining)
            if (skipped > 0) {
                remaining -= skipped
                continue
            }
            // skip() may legitimately return 0; fall back to reading.
            val toRead = minOf(remaining, scratch.size.toLong()).toInt()
            val read = read(scratch, 0, toRead)
            if (read < 0) return
            remaining -= read
        }
    }
}

/** Base type for archive problems, so callers can tell them apart from unrelated failures. */
internal sealed class ArchiveException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

/** The requested member is genuinely absent from an otherwise readable archive. */
internal class MissingEntryException(message: String) : ArchiveException(message)

/** The archive ended mid-entry: almost always an interrupted or corrupted download. */
internal class TruncatedArchiveException(
    message: String,
    cause: Throwable? = null,
) : ArchiveException(message, cause)

/** The archive contains a header this reader considers invalid or unsafe. */
internal class MalformedArchiveException(message: String) : ArchiveException(message)
