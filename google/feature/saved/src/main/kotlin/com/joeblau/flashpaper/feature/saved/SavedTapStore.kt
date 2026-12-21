package com.joeblau.flashpaper.feature.saved

import android.content.Context
import android.system.Os
import com.joeblau.flashpaper.core.model.CaptureMediaType
import com.joeblau.flashpaper.core.model.SavedTapRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.NoSuchFileException as NioNoSuchFileException
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Media classification helpers shared across [SavedTapStore], [SavedTapsViewModel],
 * [SavedTapCard], [SavedTapPagerScreen], and [AndroidMediaStoreExporter].
 *
 * Supports both Android captures (`.mp4`) and cross-platform iOS taps (`.mov`, `.m4v`).
 */
object SavedTapMedia {
    private val VIDEO_EXTENSIONS: Set<String> = setOf("mp4", "mov", "m4v")

    fun isVideo(file: File): Boolean =
        file.extension.lowercase(Locale.US) in VIDEO_EXTENSIONS

    fun mediaType(file: File): CaptureMediaType =
        if (isVideo(file)) CaptureMediaType.VIDEO else CaptureMediaType.PHOTO

    fun mimeType(file: File): String = when (file.extension.lowercase(Locale.US)) {
        "mp4", "m4v" -> "video/mp4"
        "mov" -> "video/quicktime"
        "png" -> "image/png"
        "webp" -> "image/webp"
        "heic", "heif" -> "image/heic"
        else -> "image/jpeg"
    }
}

/**
 * Local on-device archive of saved taps, mirroring
 * `apple/Flashpaper/Types/Root/LoggedIn/Subscribed/Menu/Saved/SavedTapStore.swift` 1:1.
 *
 * Key invariants:
 * - Account-scoped under `<baseDir>/SavedTaps/<sha256_hex(accountUid ?: "local")>` where
 *   [forAccount] uses `context.noBackupFilesDir` (Android's Auto Backup exclusion equivalent
 *   of iOS `URLResourceValues.isExcludedFromBackup = true`) and writes a hidden `.nomedia`
 *   marker so Android MediaStore never indexes private saved taps.
 * - [save] is idempotent and prefers POSIX hard links (`Os.link` / `Files.createLink`) so
 *   large videos take O(1) extra storage and survive destructive inbox unlinking, falling
 *   back to an atomic hidden-temp-file copy across filesystems.
 * - [remove] and [removeAll] run on [Dispatchers.IO], unlink ONLY gallery copies inside
 *   [directory], ignore missing files, continue deleting remaining items on partial errors,
 *   and surface the first non-missing failure.
 * - [listItems] returns regular non-hidden files sorted newest-first (`descending` by filename).
 */
class SavedTapStore(
    val directory: File,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val linkFile: (source: File, destination: File) -> Unit = DefaultFileLinker::linkOrCopy,
    private val deleteFile: (file: File) -> Unit = DefaultFileDeleter::delete,
    private val readExtendedAttribute: (file: File, name: String) -> ByteArray? = { file, name ->
        runCatching { Os.getxattr(file.absolutePath, name) }.getOrNull()
    },
    private val writeExtendedAttribute: (file: File, name: String, value: ByteArray) -> Unit = { file, name, value ->
        runCatching { Os.setxattr(file.absolutePath, name, value, 0) }
    },
) : SavedTapRepository {

    private val activeExportSnapshotGates =
        ConcurrentHashMap<String, CopyOnWriteArrayList<CompletableDeferred<Unit>>>()

    /**
     * Registers a per-file export snapshot barrier so [remove] and [removeAll] wait until an
     * in-flight Photos export has read/hard-linked [file] before unlinking it from [directory] (F201).
     */
    internal fun acquireExportSnapshotGate(file: File): () -> Unit {
        val key = runCatching { destinationFor(file).absolutePath }.getOrElse { file.absolutePath }
        val gate = CompletableDeferred<Unit>()
        val gates = activeExportSnapshotGates.computeIfAbsent(key) { CopyOnWriteArrayList() }
        gates.add(gate)
        val released = AtomicBoolean(false)
        return {
            if (released.compareAndSet(false, true)) {
                gate.complete(Unit)
                gates.remove(gate)
                activeExportSnapshotGates.compute(key) { _, existing ->
                    if (existing == null || existing.isEmpty()) null else existing
                }
            }
        }
    }

    private suspend fun awaitExportSnapshotGates(destination: File) {
        val key = destination.absolutePath
        while (true) {
            val snapshot = activeExportSnapshotGates[key]?.toList().orEmpty()
            if (snapshot.isEmpty()) return
            snapshot.forEach { it.await() }
        }
    }

    fun destinationFor(source: File): File {
        val name = source.name
        require(name.isNotBlank() && name != "." && name != "..") {
            "Invalid saved tap filename: '${source.path}'"
        }
        return File(directory, name)
    }

    override suspend fun contains(source: File): Boolean = withContext(ioDispatcher) {
        val name = source.name
        if (name.isBlank() || name == "." || name == "..") return@withContext false
        val dest = File(directory, name)
        dest.exists() && dest.isFile
    }

    override suspend fun save(source: File): Result<File> = withContext(ioDispatcher) {
        try {
            if (!source.exists() || !source.isFile) {
                throw NioNoSuchFileException(source.path)
            }
            ensureDirectoryReady()
            val destination = destinationFor(source)
            // Idempotent: if this tap is already archived, preserve it without error.
            if (destination.exists() && destination.isFile) {
                copyMovieHint(source, destination, "sender")
                copyMovieHint(source, destination, "group")
                return@withContext Result.success(destination)
            }
            linkFile(source, destination)
            if (!destination.exists() || !destination.isFile) {
                runCatching { deleteFile(destination) }
                throw IOException("Failed to materialize saved tap at ${destination.path}")
            }
            copyMovieHint(source, destination, "sender")
            copyMovieHint(source, destination, "group")
            Result.success(destination)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            Result.failure(error)
        }
    }

    override suspend fun remove(source: File): Result<Unit> = withContext(ioDispatcher) {
        try {
            val destination = destinationFor(source)
            awaitExportSnapshotGates(destination)
            try {
                deleteFile(destination)
            } catch (error: Throwable) {
                if (!isMissingFileError(error)) {
                    throw error
                }
            }
            Result.success(Unit)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            Result.failure(error)
        }
    }

    /**
     * Unlink only gallery copies. A missing item is already gone, and one failed
     * removal must not prevent the rest of a batch selection from being deleted.
     */
    override suspend fun removeAll(sources: List<File>): Result<Unit> = withContext(ioDispatcher) {
        var firstFailure: Throwable? = null
        for (source in sources) {
            try {
                val destination = destinationFor(source)
                awaitExportSnapshotGates(destination)
                deleteFile(destination)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                if (!isMissingFileError(error) && firstFailure == null) {
                    firstFailure = error
                }
            }
        }
        if (firstFailure != null) Result.failure(firstFailure) else Result.success(Unit)
    }

    override suspend fun listItems(): Result<List<File>> = withContext(ioDispatcher) {
        runCatching {
            if (!directory.exists()) {
                return@runCatching emptyList()
            }
            if (!directory.isDirectory) {
                throw IOException("Saved taps path is not a directory: ${directory.path}")
            }
            Files.list(directory.toPath()).use { stream ->
                val result = mutableListOf<File>()
                val iterator = stream.iterator()
                while (iterator.hasNext()) {
                    val path = iterator.next()
                    val file = path.toFile()
                    if (!file.name.startsWith(".") && Files.isRegularFile(path)) {
                        result.add(file)
                    }
                }
                result.sortByDescending { it.name }
                result
            }
        }
    }

    private fun copyMovieHint(source: File, destination: File, field: String) {
        // Hard-linked files share the same inode and already inherit extended attributes.
        if (runCatching { Files.isSameFile(source.toPath(), destination.toPath()) }.getOrDefault(false)) {
            return
        }
        val attribute = "user.flashpaper.$field"
        val value = runCatching { readExtendedAttribute(source, attribute) }.getOrNull() ?: return
        runCatching { writeExtendedAttribute(destination, attribute, value) }
    }

    private fun ensureDirectoryReady() {
        if (!directory.exists() && !directory.mkdirs() && !directory.isDirectory) {
            throw IOException("Could not create saved taps directory: ${directory.path}")
        }
        if (!directory.isDirectory) {
            throw IOException("Saved taps path is not a directory: ${directory.path}")
        }
        val noMedia = File(directory, NOMEDIA_FILENAME)
        if (!noMedia.exists()) {
            runCatching { noMedia.createNewFile() }
        }
    }

    internal object DefaultFileLinker {
        fun linkOrCopy(source: File, destination: File) {
            // 1. Prefer Android POSIX Os.link when running on real Android runtime.
            runCatching {
                Os.link(source.absolutePath, destination.absolutePath)
            }
            if (destination.exists() && destination.isFile) {
                return
            }

            // 2. POSIX hard link via java.nio.file (works on both Android API 26+ and JVM).
            val nioLinked = runCatching {
                Files.createLink(destination.toPath(), source.toPath())
                true
            }.recoverCatching { error ->
                if (error is FileAlreadyExistsException && destination.exists() && destination.isFile) {
                    true
                } else {
                    false
                }
            }.getOrDefault(false)

            if (nioLinked && destination.exists() && destination.isFile) {
                return
            }

            // 3. Cross-filesystem or restricted-storage fallback: atomic hidden temp-file copy.
            atomicCopy(source, destination)
        }

        internal fun atomicCopy(source: File, destination: File) {
            val parent = destination.parentFile
                ?: throw IOException("Saved tap destination has no parent directory: ${destination.path}")
            val tempFile = File.createTempFile(".tmp_saved_tap_", ".part", parent)
            var moved = false
            try {
                Files.copy(source.toPath(), tempFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                try {
                    Files.move(
                        tempFile.toPath(),
                        destination.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE,
                    )
                    moved = true
                } catch (_: IOException) {
                    Files.move(
                        tempFile.toPath(),
                        destination.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                    moved = true
                }
            } finally {
                if (!moved) {
                    tempFile.delete()
                }
            }
        }
    }

    internal object DefaultFileDeleter {
        fun delete(file: File) {
            if (!file.exists()) return
            Files.deleteIfExists(file.toPath())
        }
    }

    companion object {
        const val ROOT_FOLDER_NAME: String = "SavedTaps"
        const val DEFAULT_ACCOUNT_KEY: String = "local"
        const val NOMEDIA_FILENAME: String = ".nomedia"

        fun accountHash(accountUid: String?): String {
            val account = accountUid?.takeIf { it.isNotBlank() } ?: DEFAULT_ACCOUNT_KEY
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(account.toByteArray(Charsets.UTF_8))
            return digest.joinToString(separator = "") { byte ->
                "%02x".format(Locale.US, byte)
            }
        }

        fun directoryForAccount(baseDir: File, accountUid: String?): File =
            File(File(baseDir, ROOT_FOLDER_NAME), accountHash(accountUid))

        /**
         * Creates an account-scoped [SavedTapStore] backed by `context.noBackupFilesDir`
         * (with fallback to `context.filesDir`) so saved taps stay excluded from cloud backup
         * while remaining on the same `/data` partition as the inbox for O(1) hard linking.
         */
        fun forAccount(
            context: Context,
            accountUid: String?,
            ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        ): SavedTapStore {
            val baseDir = context.noBackupFilesDir ?: context.filesDir
            return forBaseDirectory(baseDir, accountUid, ioDispatcher)
        }

        fun forBaseDirectory(
            baseDir: File,
            accountUid: String?,
            ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        ): SavedTapStore = SavedTapStore(
            directory = directoryForAccount(baseDir, accountUid),
            ioDispatcher = ioDispatcher,
        )

        internal fun isMissingFileError(error: Throwable): Boolean =
            error is NioNoSuchFileException ||
                error is kotlin.io.NoSuchFileException ||
                error is FileNotFoundException
    }
}
