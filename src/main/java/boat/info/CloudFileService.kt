package boat.info

import boat.config.BoatSettings
import boat.utilities.LoggerDelegate
import boat.utilities.RcloneUploader
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import org.springframework.cache.annotation.Cacheable
import org.springframework.stereotype.Service
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.function.Consumer

@Service
class CloudFileService(
    /** The rclone program, another one in tests. */
    private val rclone: String = "rclone",
    private val listingTimeoutSeconds: Long = LISTING_TIMEOUT_SECONDS,
    private val settings: BoatSettings = BoatSettings(),
) {
    private val certificateArguments: List<String> get() = RcloneUploader.certificateArguments(settings.rcloneNoCheckCertificate)

    @Volatile
    var isCacheFilled = false

    /** A build of the search cache (the listings of all letter folders): when it ended, how long it took and how many folders it listed. */
    data class CacheBuild(val finishedAt: java.time.Instant, val duration: java.time.Duration, val folders: Int)

    /** The last build of the search cache which finished, null before the first one. */
    @Volatile
    var lastCacheBuild: CacheBuild? = null

    /** When the build of the search cache which is running started, null if none is running. */
    @Volatile
    var cacheBuildStartedAt: java.time.Instant? = null

    private class RcloneResult(val output: String, val error: String, val exitCode: Int)

    /** A file or folder directly in a folder of the remote, [size] is -1 for folders and unknown sizes. */
    data class RemoteEntry(val name: String, val isDirectory: Boolean, val size: Long, val modTime: String?)

    companion object {
        private val logger by LoggerDelegate()

        /** A recursive listing of a whole letter folder of the library takes a while on the remote. */
        const val LISTING_TIMEOUT_SECONDS = 300L
        private const val DIRECTORY_CHECK_TIMEOUT_SECONDS = 60L
        private const val ABOUT_TIMEOUT_SECONDS = 60L
        private const val BROWSE_TIMEOUT_SECONDS = 60L
        private const val DELETE_TIMEOUT_SECONDS = 60L
        private const val STAT_TIMEOUT_SECONDS = 60L
        /** A remote without server side moves copies the file, which takes a while. */
        private const val MOVE_TIMEOUT_SECONDS = 300L
        // the exit codes of rclone for "directory not found" and "file not found"
        private val NOT_FOUND_EXIT_CODES = setOf(3, 4)

        /** Reading the output blocks until rclone ends, so not on the common pool, where it would hold threads others need. */
        private val outputReaders = Executors.newVirtualThreadPerTaskExecutor()

        /** The arguments are passed to rclone directly instead of through a shell, so paths can't break out of the command. */
        internal fun buildLsjsonCommand(destinationPath: String, certificateArguments: List<String> = emptyList()): List<String> =
            listOf("rclone") + certificateArguments + "lsjson" +
                    (if (destinationPath.contains("/transfer/")) emptyList() else listOf("--recursive")) +
                    destinationPath

        /**
         * Whether [path] is a folder on this machine (an absolute path like `/mnt/library/Movies/a/`), which is listed
         * directly instead of through rclone. Remotes (`name:path`) and relative paths are left to rclone.
         */
        internal fun isLocalPath(path: String): Boolean = path.startsWith("/") && File(path).isAbsolute
    }

    /** A file or folder found below a local folder, [path] is relative to it with `/` between the folders. */
    private class LocalEntry(val path: String, val isDirectory: Boolean, val size: Long)

    /** The base folder of a local listing doesn't exist. */
    private class LocalFolderMissing : Exception()

    /**
     * Lists the local folder [base] down to [maxDepth] (1 = only what is directly in it) like `rclone lsjson` would:
     * files and folders, without symbolic links (rclone skips them too), sorted. A folder below it which can't be read
     * is left out with a warning. Throws [LocalFolderMissing] if [base] doesn't exist; null if it can't be read or the
     * listing takes longer than the rclone listings may (a hanging network mount).
     */
    private fun listLocal(base: String, maxDepth: Int = Int.MAX_VALUE): List<LocalEntry>? {
        val root = Path.of(base)
        if (!Files.exists(root)) throw LocalFolderMissing()
        if (!Files.isDirectory(root) || !Files.isReadable(root)) {
            logger.warn("can't list the local folder [{}]", base)
            return null
        }
        val walk = CompletableFuture.supplyAsync({
            val entries = ArrayList<LocalEntry>()
            fun relative(path: Path) = root.relativize(path).joinToString("/")
            Files.walkFileTree(root, emptySet(), maxDepth, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (Thread.currentThread().isInterrupted) return FileVisitResult.TERMINATE
                    if (dir != root) entries += LocalEntry(relative(dir), true, -1)
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    // at maxDepth folders come here instead of to preVisitDirectory
                    when {
                        attrs.isDirectory -> entries += LocalEntry(relative(file), true, -1)
                        attrs.isRegularFile -> entries += LocalEntry(relative(file), false, attrs.size())
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                    if (file == root) throw exc
                    if (exc !is NoSuchFileException) logger.warn("can't list [{}]: {}", file, exc.toString())
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                    if (exc != null) logger.warn("can't list all of [{}]: {}", dir, exc.toString())
                    return FileVisitResult.CONTINUE
                }
            })
            entries.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.path })
        }, outputReaders)
        return try {
            walk.get(listingTimeoutSeconds, TimeUnit.SECONDS)
        } catch (e: java.util.concurrent.TimeoutException) {
            walk.cancel(true)
            logger.warn("listing the local folder [{}] took more than {}s, stopped it", base, listingTimeoutSeconds)
            null
        } catch (e: java.util.concurrent.ExecutionException) {
            logger.warn("can't list the local folder [{}]: {}", base, e.cause?.toString())
            null
        }
    }

    /** [listLocal], but null with a warning if the folder doesn't exist, as rclone fails on a missing folder. */
    private fun listLocalExisting(base: String): List<LocalEntry>? = try {
        listLocal(base)
    } catch (e: LocalFolderMissing) {
        logger.warn("can't list [{}]: the folder doesn't exist", base)
        null
    }

    /** Whether rclone can list the folder (an empty one is fine), false if it or its remote doesn't exist or can't be reached. */
    fun isDirectoryReachable(path: String): Boolean {
        val command = listOf("rclone") + certificateArguments + listOf("lsjson", "--max-depth", "1", path)
        return try {
            val result = run(command, DIRECTORY_CHECK_TIMEOUT_SECONDS)
            if (result != null && result.exitCode != 0) logger.warn("rclone can't list [{}]: {}", path, result.error.trim())
            result != null && result.exitCode == 0
        } catch (e: Exception) {
            logger.warn("rclone can't list [{}]: {}", path, e.message)
            false
        }
    }

    /** The free space on the remote of [path] in bytes, from `rclone about`, null if rclone fails or the remote doesn't tell. */
    fun getFreeSpaceInBytes(path: String): Long? {
        val command = listOf("rclone") + certificateArguments + listOf("about", "--json", path)
        var output = ""
        return try {
            val result = run(command, ABOUT_TIMEOUT_SECONDS) ?: return null
            output = result.output
            if (result.exitCode != 0) {
                logger.warn("rclone can't tell the free space of [{}]: {}", path, result.error.trim())
                return null
            }
            val jsonElement = JsonParser.parseString(output)
            if (!jsonElement.isJsonObject) return null
            jsonElement.asJsonObject["free"]?.takeIf { it.isJsonPrimitive }?.asLong
        } catch (e: Exception) {
            logger.warn("rclone can't tell the free space of [{}]: {}\nOutput from process:\n{}", path, e.message, output)
            null
        }
    }

    /**
     * The files and folders directly in [path] (not recursive), folders first, null if rclone can't list it.
     */
    fun listDirectory(path: String): List<RemoteEntry>? {
        val command = listOf("rclone") + certificateArguments + listOf("lsjson", "--max-depth", "1", path)
        return try {
            val result = run(command, BROWSE_TIMEOUT_SECONDS) ?: return null
            if (result.exitCode != 0) {
                logger.warn("rclone can't list [{}]: {}", path, result.error.trim())
                return null
            }
            val json = JsonParser.parseString(result.output)
            if (!json.isJsonArray) return null
            json.asJsonArray.filter { it.isJsonObject }.map { it.asJsonObject }.map { entry ->
                RemoteEntry(
                    name = (entry["Name"] ?: entry["Path"]).asString,
                    isDirectory = entry["IsDir"]?.asBoolean == true,
                    size = entry["Size"]?.asLong ?: -1,
                    modTime = entry["ModTime"]?.asString,
                )
            }.sortedWith(compareBy<RemoteEntry> { !it.isDirectory }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name })
        } catch (e: Exception) {
            logger.warn("rclone can't list [{}]: {}", path, e.message)
            null
        }
    }

    /** The files in [path] and its folders, relative to it, null if rclone can't list it. */
    fun listFilesRecursively(path: String): List<String>? {
        if (isLocalPath(path)) return listLocalExisting(path)?.filterNot { it.isDirectory }?.map { it.path }
        val command = listOf("rclone") + certificateArguments +
                listOf("lsjson", "--recursive", "--files-only", "--no-modtime", "--no-mimetype", path)
        return try {
            val result = run(command, listingTimeoutSeconds) ?: return null
            if (result.exitCode != 0) {
                logger.warn("rclone can't list [{}]: {}", path, result.error.trim())
                return null
            }
            val json = JsonParser.parseString(result.output)
            if (!json.isJsonArray) return null
            json.asJsonArray.map { it.asJsonObject["Path"].asString }.sortedWith(String.CASE_INSENSITIVE_ORDER)
        } catch (e: Exception) {
            logger.warn("rclone can't list [{}]: {}", path, e.message)
            null
        }
    }

    /** A file below a listed folder, [path] is relative to it. */
    data class RemoteFile(val path: String, val size: Long)

    /** The files in [path] and its folders with their size in bytes, null if rclone can't list it. */
    fun listFilesWithSizeRecursively(path: String): List<RemoteFile>? {
        if (isLocalPath(path)) return listLocalExisting(path)?.filterNot { it.isDirectory }?.map { RemoteFile(it.path, it.size) }
        val command = listOf("rclone") + certificateArguments +
                listOf("lsjson", "--recursive", "--files-only", "--no-modtime", "--no-mimetype", path)
        return try {
            val result = run(command, listingTimeoutSeconds) ?: return null
            if (result.exitCode != 0) {
                logger.warn("rclone can't list [{}]: {}", path, result.error.trim())
                return null
            }
            val json = JsonParser.parseString(result.output)
            if (!json.isJsonArray) return null
            json.asJsonArray.map { it.asJsonObject }.map { RemoteFile(it["Path"].asString, it["Size"]?.asLong ?: -1) }
                .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.path })
        } catch (e: Exception) {
            logger.warn("rclone can't list [{}]: {}", path, e.message)
            null
        }
    }

    /** The folders in [path] and below it, relative to it, null if rclone can't list it. */
    fun listDirectoriesRecursively(path: String): List<String>? {
        if (isLocalPath(path)) return listLocalExisting(path)?.filter { it.isDirectory }?.map { it.path }
        val command = listOf("rclone") + certificateArguments +
                listOf("lsjson", "--recursive", "--dirs-only", "--no-modtime", "--no-mimetype", path)
        return try {
            val result = run(command, listingTimeoutSeconds) ?: return null
            if (result.exitCode != 0) {
                logger.warn("rclone can't list [{}]: {}", path, result.error.trim())
                return null
            }
            val json = JsonParser.parseString(result.output)
            if (!json.isJsonArray) return null
            json.asJsonArray.map { it.asJsonObject["Path"].asString }.sortedWith(String.CASE_INSENSITIVE_ORDER)
        } catch (e: Exception) {
            logger.warn("rclone can't list [{}]: {}", path, e.message)
            null
        }
    }

    /**
     * Deletes the folder at [path] with `rclone rmdir`, which refuses a folder with files or folders in it. Null on
     * success, otherwise why it failed.
     */
    fun deleteEmptyDirectory(path: String): String? {
        val command = listOf("rclone") + certificateArguments + listOf("rmdir", path)
        return try {
            val result = run(command, DELETE_TIMEOUT_SECONDS) ?: return "rclone took too long"
            if (result.exitCode == 0) null
            else result.error.trim().lines().lastOrNull { it.isNotBlank() } ?: "rclone failed with exit code ${result.exitCode}"
        } catch (e: Exception) {
            logger.warn("rclone can't delete the folder [{}]: {}", path, e.message)
            e.message ?: "rclone failed"
        }
    }

    /**
     * Deletes the single file at [path] with `rclone deletefile`, which refuses folders. Null on success, otherwise
     * why it failed.
     */
    fun deleteFile(path: String): String? {
        val command = listOf("rclone") + certificateArguments + listOf("deletefile", path)
        return try {
            val result = run(command, DELETE_TIMEOUT_SECONDS) ?: return "rclone took too long"
            if (result.exitCode == 0) null
            else result.error.trim().lines().lastOrNull { it.isNotBlank() }?.takeIf { it.isNotBlank() } ?: "rclone failed with exit code ${result.exitCode}"
        } catch (e: Exception) {
            logger.warn("rclone can't delete [{}]: {}", path, e.message)
            e.message ?: "rclone failed"
        }
    }

    /** Whether there is a file or folder at [path], null if rclone can't tell. */
    fun exists(path: String): Boolean? {
        val command = listOf("rclone") + certificateArguments + listOf("lsjson", "--stat", path)
        return try {
            val result = run(command, STAT_TIMEOUT_SECONDS) ?: return null
            when (result.exitCode) {
                0 -> true
                in NOT_FOUND_EXIT_CODES -> false
                else -> null.also { logger.warn("rclone can't stat [{}]: {}", path, result.error.trim()) }
            }
        } catch (e: Exception) {
            logger.warn("rclone can't stat [{}]: {}", path, e.message)
            null
        }
    }

    /**
     * Moves the single file [source] to [target] with `rclone moveto`. It overwrites, so check [exists] first. Null on
     * success, otherwise why it failed.
     */
    fun moveFile(source: String, target: String): String? {
        val command = listOf("rclone") + certificateArguments + listOf("moveto", source, target)
        return try {
            val result = run(command, MOVE_TIMEOUT_SECONDS) ?: return "rclone took too long"
            if (result.exitCode == 0) null
            else result.error.trim().lines().lastOrNull { it.isNotBlank() } ?: "rclone failed with exit code ${result.exitCode}"
        } catch (e: Exception) {
            logger.warn("rclone can't move [{}] to [{}]: {}", source, target, e.message)
            e.message ?: "rclone failed"
        }
    }

    /**
     * The files in the folder, null if rclone can't list it. An empty or missing folder is cached like any other, only a
     * failed listing is tried again the next time.
     */
    @Cacheable("filesCache", unless = "#result == null")
    fun getFilesInPath(destinationPath: String): List<String>? = listFilesShared(destinationPath)

    /**
     * Like [getFilesInPath], but always listed and not from the cache, null if it can't be listed. A listing of
     * the same folder which is running already is waited for instead of starting another one.
     */
    fun getFilesInPathUncached(destinationPath: String): List<String>? = listFilesShared(destinationPath)

    /** The listings which are running by their folder, so a folder is listed only once at a time. */
    private val runningListings = ConcurrentHashMap<String, CompletableFuture<List<String>?>>()

    /**
     * A recursive listing takes up to minutes. Asked for the same folder at the same time (the search, the queue and the
     * refresh of the cache), rclone lists it once and all of them get that listing.
     */
    private fun listFilesShared(destinationPath: String): List<String>? {
        val listing = CompletableFuture<List<String>?>()
        val running = runningListings.putIfAbsent(destinationPath, listing)
        if (running != null) {
            logger.debug("waiting for the listing of [{}] which is running", destinationPath)
            return running.join()
        }
        try {
            return listFiles(destinationPath, 3).also { listing.complete(it) }
        } catch (e: Throwable) {
            listing.completeExceptionally(e)
            throw e
        } finally {
            runningListings.remove(destinationPath, listing)
        }
    }

    fun getFilesInPathWithRetries(destinationPath: String, retriesLeft: Int): List<String> =
        listFiles(destinationPath, retriesLeft).orEmpty()

    private fun listFiles(destinationPath: String, retriesLeft: Int): List<String>? {
        if (isLocalPath(destinationPath)) return listFilesLocally(destinationPath)
        val fileList: MutableList<String> = ArrayList()
        val startCounter = System.currentTimeMillis()
        logger.debug("Search in [$destinationPath]")
        val command = buildLsjsonCommand(destinationPath, certificateArguments)
        logger.debug(command.joinToString(" "))
        var output = ""
        var error = ""
        try {
            val result = run(command, listingTimeoutSeconds) ?: return null
            output = result.output
            error = result.error
            if (error.contains("limit") && output.isEmpty() && retriesLeft > 0) {
                Thread.sleep(2000)
                return listFiles(destinationPath, retriesLeft - 1)
            }
            if (error.contains("directory not found")) {
                return emptyList()
            }
            val jsonElement = JsonParser.parseString(output)
            if (jsonElement.isJsonArray) {
                jsonElement.asJsonArray
                    .forEach(Consumer { jsonElement1: JsonElement -> fileList.add(destinationPath + jsonElement1.asJsonObject["Path"].asString) })
            } else if (jsonElement.isJsonObject) {
                fileList.add(destinationPath + jsonElement.asJsonObject["Path"].asString)
            }
            if (fileList.isEmpty() && (result.exitCode != 0 || !jsonElement.isJsonArray)) {
                logger.warn("rclone can't list [{}]: {}", destinationPath, error.trim())
                return null
            }
        } catch (e: Exception) {
            logger.error("{}\nPath: [$destinationPath]\nOutput from process:\n{}\nError from Process:\n{}", e.message, output, error, e)
            return null
        }
        logger.info("Took {}ms with [$destinationPath] for ${fileList.size} files", System.currentTimeMillis() - startCounter)
        return fileList
    }

    /** [listFiles] for a local folder: the same paths rclone would give, files and folders, `transfer` not recursive. */
    private fun listFilesLocally(destinationPath: String): List<String>? {
        val startCounter = System.currentTimeMillis()
        val entries = try {
            listLocal(destinationPath, if (destinationPath.contains("/transfer/")) 1 else Int.MAX_VALUE) ?: return null
        } catch (e: LocalFolderMissing) {
            return emptyList()
        }
        val fileList = entries.map { destinationPath + it.path }
        logger.info("Took {}ms with local [$destinationPath] for ${fileList.size} files", System.currentTimeMillis() - startCounter)
        return fileList
    }

    /**
     * Runs rclone and reads its output and errors while it runs: a listing is several MB, with nobody reading, rclone
     * would wait on the full pipe. Null if rclone didn't finish within [timeoutSeconds].
     */
    private fun run(command: List<String>, timeoutSeconds: Long): RcloneResult? {
        val process = ProcessBuilder(listOf(rclone) + command.drop(1))
            .directory(File(System.getProperty("user.home")))
            .start()
        val output = CompletableFuture.supplyAsync({ process.inputStream.readAllBytes().toString(Charsets.UTF_8) }, outputReaders)
        val error = CompletableFuture.supplyAsync({ process.errorStream.readAllBytes().toString(Charsets.UTF_8) }, outputReaders)
        if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
            // with its children, they would keep the output open
            process.descendants().forEach { it.destroyForcibly() }
            process.destroyForcibly()
            logger.warn("rclone took more than {}s, stopped it: {}", timeoutSeconds, command.joinToString(" "))
            return null
        }
        return RcloneResult(output.get(5, TimeUnit.SECONDS), error.get(5, TimeUnit.SECONDS), process.exitValue())
    }
}
