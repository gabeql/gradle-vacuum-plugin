package io.github.gabeql.vacuum

import io.github.gabeql.vacuum.internal.MissingEntryException
import io.github.gabeql.vacuum.internal.TarGzExtractor
import io.github.gabeql.vacuum.internal.TruncatedArchiveException
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URI
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Downloads and caches the pinned vacuum binary described by a [VacuumToolSpec].
 *
 * Design notes:
 *  - The cache lives under the Gradle user home, so the binary is fetched once per machine and
 *    shared by every project and every build, rather than once per project `build/` directory.
 *  - Resolution is guarded by an in-process lock plus an inter-process file lock. Parallel Gradle
 *    workers in one daemon, and concurrent builds in separate processes, can all resolve the same
 *    tool without racing on the same directory.
 *  - Installation is atomic: work happens in a temporary sibling directory that is moved into place
 *    only on success, so an interrupted build can never leave a half-extracted binary that later
 *    looks like a valid cache hit.
 *  - There is **no** fallback to a system-installed `vacuum`. If acquisition fails the build fails
 *    with an actionable message, because silently linting with an unpinned local CLI is exactly the
 *    class of drift this plugin exists to remove.
 */
internal class VacuumToolResolver(private val cacheRoot: File) {

    /**
     * Returns the executable for [spec], acquiring it on first use.
     *
     * @param offline when true, only a pre-populated cache entry is acceptable.
     */
    fun resolve(spec: VacuumToolSpec, offline: Boolean = false): File {
        val installDir = File(cacheRoot, spec.cacheKey)
        val marker = File(installDir, INSTALL_MARKER)

        // Fast path: a completed install needs no lock at all.
        existingExecutable(spec, installDir, marker)?.let { return it }

        if (offline) {
            throw VacuumToolException(
                "Gradle is running in --offline mode but vacuum ${spec.version} is not in the " +
                    "local tool cache ($installDir). Run once with network access to populate it.",
            )
        }

        return withLock(installDir) {
            // Re-check under the lock: another process may have installed while we waited.
            existingExecutable(spec, installDir, marker) ?: install(spec, installDir, marker)
        }
    }

    private fun existingExecutable(spec: VacuumToolSpec, installDir: File, marker: File): File? {
        if (!marker.isFile) return null
        return executableIn(spec, installDir).takeIf { it.isFile }
    }

    /** The location the executable occupies once [spec] is installed into [installDir]. */
    private fun executableIn(spec: VacuumToolSpec, installDir: File): File =
        File(installDir, "bin/${spec.executableName}")

    private fun install(spec: VacuumToolSpec, installDir: File, marker: File): File {
        // Unique per process *and* per thread: the in-process lock serialises same-tool installs, but
        // unrelated versions install concurrently and must never share a staging path.
        val staging = File(
            installDir.parentFile,
            "${installDir.name}.tmp-${ProcessHandle.current().pid()}-${Thread.currentThread().id}",
        )
        staging.deleteRecursively()
        staging.mkdirs()

        try {
            installRelease(spec, staging)

            val executable = executableIn(spec, staging)
            if (!executable.isFile) {
                throw VacuumToolException(
                    "Installed vacuum ${spec.version} but no executable appeared at " +
                        "${executable.relativeToOrSelf(staging)}.",
                )
            }
            executable.setExecutable(true, false)
            // The marker is written last, so a directory only ever looks complete once it is.
            File(staging, INSTALL_MARKER).writeText("${spec.toolName} ${spec.version}\n")

            publish(staging, installDir)
        } catch (t: Throwable) {
            staging.deleteRecursively()
            throw t
        }

        val executable = executableIn(spec, installDir)
        executable.setExecutable(true, false)
        check(marker.isFile) { "Install marker missing after installing vacuum ${spec.version}." }
        return executable
    }

    /**
     * Moves a completed staging directory into its final location.
     *
     * The existing entry is only removed once the replacement is ready to take its place, and any
     * failure clears the destination entirely. A half-copied directory must never survive, because
     * [existingExecutable] would then treat it as a valid cache hit forever.
     */
    private fun publish(staging: File, installDir: File) {
        installDir.parentFile?.mkdirs()

        try {
            Files.move(
                staging.toPath(),
                installDir.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
            return
        } catch (_: IOException) {
            // Atomic move is unavailable across filesystems; fall through to the copy path.
        } catch (_: UnsupportedOperationException) {
            // Likewise on filesystems that cannot honour ATOMIC_MOVE.
        }

        try {
            installDir.deleteRecursively()
            staging.copyRecursively(installDir, overwrite = true)
            staging.deleteRecursively()
        } catch (t: Throwable) {
            // A partial copy is worse than no copy: it would look complete to later builds.
            installDir.deleteRecursively()
            throw t
        }
    }

    private fun installRelease(spec: VacuumToolSpec, staging: File) {
        val archive = File(staging, "download.tar.gz")
        download(spec.downloadUrl, archive, spec.version)

        spec.sha256?.let { expected ->
            val actual = sha256(archive)
            if (!actual.equals(expected, ignoreCase = true)) {
                throw VacuumToolException(
                    "Checksum mismatch for vacuum ${spec.version}.\n" +
                        "  expected sha256: $expected\n" +
                        "  actual   sha256: $actual\n" +
                        "  url: ${spec.downloadUrl}",
                )
            }
        }

        val target = File(staging, "bin/${spec.executableName}")
        try {
            TarGzExtractor.extractFile(archive, spec.executableName, target)
        } catch (e: TruncatedArchiveException) {
            throw VacuumToolException(
                "The vacuum ${spec.version} download from ${spec.downloadUrl} appears to be " +
                    "truncated or corrupt. Re-run the build to download it again.",
                e,
            )
        } catch (e: MissingEntryException) {
            throw VacuumToolException(
                "Could not find '${spec.executableName}' inside the vacuum ${spec.version} archive " +
                    "downloaded from ${spec.downloadUrl}.",
                e,
            )
        } catch (e: IllegalStateException) {
            throw VacuumToolException(
                "The vacuum ${spec.version} archive downloaded from ${spec.downloadUrl} could not " +
                    "be read: ${e.message}",
                e,
            )
        }
        archive.delete()
    }

    private fun download(url: String, target: File, version: String) {
        target.parentFile?.mkdirs()
        var remaining = MAX_REDIRECTS
        var current = url

        while (true) {
            val connection = URI.create(current).toURL().openConnection() as HttpURLConnection
            connection.connectTimeout = TimeUnit.SECONDS.toMillis(30).toInt()
            connection.readTimeout = TimeUnit.MINUTES.toMillis(5).toInt()
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("Accept", "application/octet-stream")
            connection.setRequestProperty("User-Agent", USER_AGENT)

            try {
                val status = connection.responseCode
                if (status in 300..399) {
                    val location = connection.getHeaderField("Location")
                        ?: throw VacuumToolException("Redirect from $current had no Location header.")
                    if (remaining-- <= 0) {
                        throw VacuumToolException("Too many redirects while downloading $url.")
                    }
                    current = URI.create(current).resolve(location).toString()
                    continue
                }

                if (status != HttpURLConnection.HTTP_OK) {
                    val detail = if (status == HttpURLConnection.HTTP_NOT_FOUND) {
                        "\nCheck that version '$version' of vacuum exists and publishes an asset " +
                            "for this platform."
                    } else {
                        ""
                    }
                    throw VacuumToolException(
                        "Failed to download vacuum $version: HTTP $status for $current.$detail",
                    )
                }

                connection.inputStream.use { input ->
                    target.outputStream().use { output -> input.copyTo(output) }
                }
                return
            } catch (e: IOException) {
                throw VacuumToolException(
                    "Failed to download vacuum $version from $current: ${e.message}",
                    e,
                )
            } finally {
                connection.disconnect()
            }
        }
    }

    /**
     * Serialises acquisition of one cache entry, both within this JVM and across processes.
     *
     * Two layers are needed. A [java.nio.channels.FileLock] is owned by the *JVM*, not the thread, so
     * a second thread in the same Gradle daemon asking for a lock the daemon already holds gets an
     * [java.nio.channels.OverlappingFileLockException] rather than blocking. The in-process lock
     * keyed on the cache entry absorbs that case; the file lock then handles genuinely separate
     * processes.
     */
    private fun <T> withLock(installDir: File, action: () -> T): T {
        val inProcessLock = IN_PROCESS_LOCKS.computeIfAbsent(installDir.absolutePath) { ReentrantLock() }
        inProcessLock.withLock {
            val lockFile = File(installDir.parentFile, "${installDir.name}.lock")
            lockFile.parentFile?.mkdirs()
            RandomAccessFile(lockFile, "rw").use { raf ->
                raf.channel.use { channel: FileChannel ->
                    val lock = channel.lock()
                    try {
                        return action()
                    } finally {
                        lock.release()
                    }
                }
            }
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(file.toPath()).use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val INSTALL_MARKER = ".install-complete"
        private const val MAX_REDIRECTS = 5
        private const val USER_AGENT = "gradle-vacuum-plugin"

        /**
         * Per-cache-entry locks, shared by every resolver in this JVM.
         *
         * Bounded by the number of distinct pinned versions a build uses, so it does not grow without
         * limit.
         */
        private val IN_PROCESS_LOCKS = ConcurrentHashMap<String, ReentrantLock>()

        /** Directory under the Gradle user home that holds every cached binary. */
        const val CACHE_DIR_NAME: String = "vacuum-cli"
    }
}

/** Raised when the pinned vacuum binary cannot be acquired. Never recovered from by using `PATH`. */
class VacuumToolException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)
