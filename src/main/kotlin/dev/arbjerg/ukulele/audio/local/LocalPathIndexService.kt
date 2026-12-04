package dev.arbjerg.ukulele.audio.local

import dev.arbjerg.ukulele.config.BotProps
import net.dv8tion.jda.api.interactions.commands.Command
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.DisposableBean
import org.springframework.stereotype.Service
import java.nio.charset.StandardCharsets
import java.nio.file.FileVisitOption
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Maintains an in-memory, TTL-cached index of local audio files and folders under
 * [BotProps.allowedLocalPaths] so Discord `/play` autocomplete never blocks on disk/SMB I/O.
 */
@Service
class LocalPathIndexService(
    private val botProps: BotProps,
) : DisposableBean {
    private val log = LoggerFactory.getLogger(LocalPathIndexService::class.java)
    private val refreshExecutor =
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "ukulele-local-path-index").apply {
                isDaemon = true
            }
        }
    private val refreshInProgress = AtomicBoolean(false)
    private val tokenToPath = ConcurrentHashMap<String, String>()

    @Volatile
    private var cachedEntries: List<IndexedLocalPath> = emptyList()

    @Volatile
    private var lastRefreshMs: Long = 0L

    data class IndexedLocalPath(
        val value: String,
        val fullPath: String,
        val label: String,
    )

    fun suggest(
        query: String,
        invokerId: String?,
        limit: Int = MAX_CHOICES,
    ): List<Command.Choice> {
        if (botProps.allowedLocalPaths.isEmpty()) return emptyList()
        if (botProps.restrictDiscordLocalPathsToOwner &&
            (botProps.ownerId.isBlank() || invokerId != botProps.ownerId)
        ) {
            return emptyList()
        }

        val now = System.currentTimeMillis()
        if (cachedEntries.isEmpty() || now - lastRefreshMs > CACHE_TTL_MS) {
            triggerAsyncRefresh()
        }

        val snapshot = cachedEntries
        if (snapshot.isEmpty()) return emptyList()

        val normalizedQuery = query.trim().lowercase(Locale.ROOT)
        val cappedLimit = limit.coerceIn(1, MAX_CHOICES)

        return snapshot
            .asSequence()
            .filter { entry ->
                normalizedQuery.isEmpty() ||
                    entry.label.lowercase(Locale.ROOT).contains(normalizedQuery) ||
                    entry.fullPath.lowercase(Locale.ROOT).contains(normalizedQuery)
            }.take(cappedLimit)
            .map { entry ->
                Command.Choice(
                    truncateChoice(entry.label),
                    truncateChoice(entry.value),
                )
            }.toList()
    }

    fun resolve(source: String): String {
        val trimmed = source.trim()
        return if (trimmed.startsWith(TOKEN_PREFIX)) {
            tokenToPath[trimmed] ?: trimmed
        } else {
            source
        }
    }

    internal fun refreshNow() {
        val entries = scanAllowedPaths()
        cachedEntries = entries
        lastRefreshMs = System.currentTimeMillis()
    }

    private fun triggerAsyncRefresh() {
        if (!refreshInProgress.compareAndSet(false, true)) return
        try {
            refreshExecutor.submit {
                try {
                    refreshNow()
                } catch (t: Throwable) {
                    log.warn("Failed to refresh local path index", t)
                } finally {
                    refreshInProgress.set(false)
                }
            }
        } catch (t: Throwable) {
            refreshInProgress.set(false)
            log.warn("Failed to schedule local path index refresh", t)
        }
    }

    private fun scanAllowedPaths(): List<IndexedLocalPath> {
        val maxEntries = (botProps.maxFolderTracks.coerceAtLeast(1) * 4).coerceAtMost(MAX_INDEXED_ENTRIES)
        val maxDepth = botProps.maxFolderDepth.coerceAtLeast(1)
        val results = mutableListOf<IndexedLocalPath>()

        for (rawRoot in botProps.allowedLocalPaths) {
            if (results.size >= maxEntries) break
            val rootPath = LocalPathInputUtils.toNormalizedPathOrNull(rawRoot) ?: continue
            if (!Files.exists(rootPath) || !Files.isDirectory(rootPath)) continue

            val visitedDirs = HashSet<Path>()
            try {
                Files.walkFileTree(
                    rootPath,
                    setOf(FileVisitOption.FOLLOW_LINKS),
                    maxDepth,
                    object : SimpleFileVisitor<Path>() {
                        override fun preVisitDirectory(
                            dir: Path,
                            attrs: BasicFileAttributes,
                        ): FileVisitResult {
                            if (results.size >= maxEntries) return FileVisitResult.TERMINATE
                            val dirName = dir.fileName?.toString()?.lowercase(Locale.ROOT) ?: ""
                            if (dir != rootPath && dirName in LocalPathInputUtils.ignoredDirectoryNames) {
                                return FileVisitResult.SKIP_SUBTREE
                            }
                            val realDir =
                                try {
                                    dir.toRealPath()
                                } catch (_: Exception) {
                                    dir.toAbsolutePath().normalize()
                                }
                            if (!visitedDirs.add(realDir)) {
                                return FileVisitResult.SKIP_SUBTREE
                            }
                            if (dir != rootPath) {
                                results.add(buildEntry(rootPath, dir, isDirectory = true))
                            }
                            return if (results.size >= maxEntries) FileVisitResult.TERMINATE else FileVisitResult.CONTINUE
                        }

                        override fun visitFile(
                            file: Path,
                            attrs: BasicFileAttributes,
                        ): FileVisitResult {
                            if (results.size >= maxEntries) return FileVisitResult.TERMINATE
                            val name = file.fileName?.toString() ?: return FileVisitResult.CONTINUE
                            val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                            if (ext in LocalPathInputUtils.supportedAudioExtensions) {
                                results.add(buildEntry(rootPath, file, isDirectory = false))
                            }
                            return if (results.size >= maxEntries) FileVisitResult.TERMINATE else FileVisitResult.CONTINUE
                        }

                        override fun visitFileFailed(
                            file: Path,
                            exc: java.io.IOException,
                        ): FileVisitResult = FileVisitResult.CONTINUE
                    },
                )
            } catch (t: Throwable) {
                log.warn("Error scanning allowed local path '{}'", rawRoot, t)
            }
        }
        return results
    }

    private fun buildEntry(
        root: Path,
        target: Path,
        isDirectory: Boolean,
    ): IndexedLocalPath {
        val fullPath = target.toAbsolutePath().normalize().toString()
        val rel =
            try {
                root.relativize(target).toString()
            } catch (_: Exception) {
                target.fileName?.toString() ?: fullPath
            }
        val rawLabel = if (isDirectory) "[Folder] $rel" else rel
        val label = truncateChoice(rawLabel)
        val value =
            if (fullPath.length <= MAX_CHOICE_CHARS) {
                fullPath
            } else {
                val token = "$TOKEN_PREFIX${shortHash(fullPath)}"
                tokenToPath[token] = fullPath
                token
            }
        return IndexedLocalPath(value = value, fullPath = fullPath, label = label)
    }

    private fun truncateChoice(text: String): String =
        if (text.length <= MAX_CHOICE_CHARS) {
            text
        } else {
            text.take(MAX_CHOICE_CHARS - 3) + "..."
        }

    private fun shortHash(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(StandardCharsets.UTF_8))
        return digest.take(6).joinToString("") { "%02x".format(it) }
    }

    override fun destroy() {
        refreshExecutor.shutdownNow()
    }

    companion object {
        const val MAX_CHOICES = 25
        const val MAX_CHOICE_CHARS = 100
        const val CACHE_TTL_MS = 5 * 60 * 1000L
        private const val MAX_INDEXED_ENTRIES = 2000
        private const val TOKEN_PREFIX = "local:"
    }
}
