package dev.arbjerg.ukulele.audio.local

import dev.arbjerg.ukulele.api.LibraryBreadcrumbDto
import dev.arbjerg.ukulele.api.LibraryBrowseResponseDto
import dev.arbjerg.ukulele.api.LibraryItemDto
import dev.arbjerg.ukulele.api.LibrarySearchResponseDto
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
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

    @Volatile
    private var inFlightRefreshLatch: CountDownLatch? = null

    @Volatile
    private var tokenToPath: Map<String, String> = emptyMap()

    @Volatile
    private var cachedEntries: List<IndexedLocalPath> = emptyList()

    @Volatile
    private var cachedRoots: List<Path> = emptyList()

    @Volatile
    private var lastRefreshMs: Long = 0L

    data class IndexedLocalPath(
        val value: String,
        val fullPath: String,
        val label: String,
        val token: String = value,
        val name: String = label,
        val relativePath: String = label,
        val isDirectory: Boolean = false,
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

        ensureIndexLoaded()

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

    fun search(
        query: String,
        offset: Int = 0,
        limit: Int = 50,
    ): LibrarySearchResponseDto {
        val safeOffset = offset.coerceAtLeast(0)
        val safeLimit = limit.coerceIn(1, MAX_SEARCH_LIMIT)
        if (botProps.allowedLocalPaths.isEmpty()) {
            return LibrarySearchResponseDto(
                items = emptyList(),
                total = 0,
                offset = safeOffset,
                limit = safeLimit,
                hasMore = false,
                indexedCount = 0,
            )
        }

        ensureIndexLoaded()

        val snapshot = cachedEntries
        if (snapshot.isEmpty()) {
            return LibrarySearchResponseDto(
                items = emptyList(),
                total = 0,
                offset = safeOffset,
                limit = safeLimit,
                hasMore = false,
                indexedCount = 0,
            )
        }

        val normalizedQuery = query.trim().lowercase(Locale.ROOT)
        val filtered =
            if (normalizedQuery.isEmpty()) {
                snapshot
            } else {
                snapshot.filter { entry ->
                    entry.relativePath.lowercase(Locale.ROOT).contains(normalizedQuery) ||
                        entry.name.lowercase(Locale.ROOT).contains(normalizedQuery) ||
                        entry.fullPath.lowercase(Locale.ROOT).contains(normalizedQuery)
                }
            }

        val total = filtered.size
        val slice =
            if (safeOffset >= total) {
                emptyList()
            } else {
                filtered.subList(safeOffset, minOf(safeOffset + safeLimit, total)).map { entry ->
                    LibraryItemDto(
                        token = entry.token,
                        name = entry.name,
                        relativePath = entry.relativePath,
                        isDirectory = entry.isDirectory,
                    )
                }
            }

        return LibrarySearchResponseDto(
            items = slice,
            total = total,
            offset = safeOffset,
            limit = safeLimit,
            hasMore = safeOffset + slice.size < total,
            indexedCount = snapshot.size,
        )
    }

    fun browse(parent: String = ""): LibraryBrowseResponseDto {
        val rootCrumb = LibraryBreadcrumbDto("", LIBRARY_ROOT_NAME)
        if (botProps.allowedLocalPaths.isEmpty()) {
            return LibraryBrowseResponseDto(
                parentToken = "",
                parentName = LIBRARY_ROOT_NAME,
                breadcrumbs = listOf(rootCrumb),
                items = emptyList(),
                indexedCount = 0,
            )
        }

        ensureIndexLoaded()
        val entries = cachedEntries
        val tokens = tokenToPath
        val roots = cachedRoots
        if (roots.isEmpty()) {
            return LibraryBrowseResponseDto(
                parentToken = "",
                parentName = LIBRARY_ROOT_NAME,
                breadcrumbs = listOf(rootCrumb),
                items = emptyList(),
                indexedCount = entries.size,
            )
        }

        val trimmedParent = parent.trim()
        if (trimmedParent.isEmpty()) {
            val items =
                if (roots.size == 1) {
                    childrenOf(roots.single(), entries)
                } else {
                    roots
                        .map { root ->
                            val full = root.toAbsolutePath().normalize().toString()
                            val name = root.fileName?.toString()?.takeIf { it.isNotBlank() } ?: full
                            LibraryItemDto(
                                token = tokenForPath(full),
                                name = name,
                                relativePath = name,
                                isDirectory = true,
                            )
                        }.sortedWith(browseItemComparator)
                }
            return LibraryBrowseResponseDto(
                parentToken = "",
                parentName = LIBRARY_ROOT_NAME,
                breadcrumbs = listOf(rootCrumb),
                items = items,
                indexedCount = entries.size,
            )
        }

        val resolvedStr = tokens[trimmedParent]
        val dirPath = resolvedStr?.let { LocalPathInputUtils.toNormalizedPathOrNull(it) }
        val owningRoot = dirPath?.let { target -> roots.firstOrNull { root -> target.startsWith(root) } }
        if (dirPath == null || owningRoot == null || !Files.isDirectory(dirPath)) {
            return LibraryBrowseResponseDto(
                parentToken = trimmedParent,
                parentName = "",
                breadcrumbs = listOf(rootCrumb),
                items = emptyList(),
                indexedCount = entries.size,
            )
        }

        val crumbs = buildBreadcrumbs(dirPath, owningRoot, multiRoot = roots.size > 1)
        return LibraryBrowseResponseDto(
            parentToken = trimmedParent,
            parentName = crumbs.last().name,
            breadcrumbs = crumbs,
            items = childrenOf(dirPath, entries),
            indexedCount = entries.size,
        )
    }

    private fun childrenOf(
        dirPath: Path,
        entries: List<IndexedLocalPath>,
    ): List<LibraryItemDto> {
        val normalizedDir = dirPath.toAbsolutePath().normalize()
        return entries
            .filter { entry ->
                val parentPath =
                    try {
                        Path
                            .of(entry.fullPath)
                            .toAbsolutePath()
                            .normalize()
                            .parent
                    } catch (_: Exception) {
                        null
                    }
                parentPath != null && parentPath == normalizedDir
            }.map { entry ->
                LibraryItemDto(
                    token = entry.token,
                    name = entry.name,
                    relativePath = entry.relativePath,
                    isDirectory = entry.isDirectory,
                )
            }.sortedWith(browseItemComparator)
    }

    private fun buildBreadcrumbs(
        targetDir: Path,
        root: Path,
        multiRoot: Boolean,
    ): List<LibraryBreadcrumbDto> {
        val crumbs = mutableListOf(LibraryBreadcrumbDto("", LIBRARY_ROOT_NAME))
        if (multiRoot) {
            val fullRoot = root.toAbsolutePath().normalize().toString()
            val rootName = root.fileName?.toString()?.takeIf { it.isNotBlank() } ?: fullRoot
            crumbs.add(LibraryBreadcrumbDto(tokenForPath(fullRoot), rootName))
        }
        if (targetDir != root) {
            val rel = root.relativize(targetDir)
            var current = root
            for (i in 0 until rel.nameCount) {
                val segment = rel.getName(i)
                current = current.resolve(segment)
                val full = current.toAbsolutePath().normalize().toString()
                crumbs.add(LibraryBreadcrumbDto(tokenForPath(full), segment.toString()))
            }
        }
        return crumbs
    }

    private fun ensureIndexLoaded() {
        val now = System.currentTimeMillis()
        if (cachedEntries.isEmpty() || now - lastRefreshMs > CACHE_TTL_MS) {
            val isColdStart = cachedEntries.isEmpty() && lastRefreshMs == 0L
            triggerAsyncRefresh()
            if (isColdStart) {
                try {
                    inFlightRefreshLatch?.await(COLD_START_WAIT_MS, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
        }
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
        val scan = scanAllowedPaths()
        tokenToPath = scan.tokens
        cachedEntries = scan.entries
        cachedRoots = scan.roots
        lastRefreshMs = System.currentTimeMillis()
    }

    private fun triggerAsyncRefresh() {
        if (!refreshInProgress.compareAndSet(false, true)) return
        val latch = CountDownLatch(1)
        inFlightRefreshLatch = latch
        try {
            refreshExecutor.submit {
                try {
                    refreshNow()
                } catch (t: Throwable) {
                    log.warn("Failed to refresh local path index", t)
                } finally {
                    latch.countDown()
                    refreshInProgress.set(false)
                }
            }
        } catch (t: Throwable) {
            latch.countDown()
            refreshInProgress.set(false)
            log.warn("Failed to schedule local path index refresh", t)
        }
    }

    private data class ScanResult(
        val entries: List<IndexedLocalPath>,
        val tokens: Map<String, String>,
        val roots: List<Path>,
    )

    private fun scanAllowedPaths(): ScanResult {
        val maxEntries = (botProps.maxFolderTracks.coerceAtLeast(1) * 4).coerceAtMost(MAX_INDEXED_ENTRIES)
        val maxDepth = botProps.maxFolderDepth.coerceAtLeast(1)
        val results = mutableListOf<IndexedLocalPath>()
        val freshTokens = HashMap<String, String>()
        val validRoots = mutableListOf<Path>()
        val seenRoots = HashSet<Path>()

        for (rawRoot in botProps.allowedLocalPaths) {
            val rootPath = LocalPathInputUtils.toNormalizedPathOrNull(rawRoot) ?: continue
            if (!Files.exists(rootPath) || !Files.isDirectory(rootPath)) continue
            if (!seenRoots.add(rootPath)) continue

            val fullRoot = rootPath.toAbsolutePath().normalize().toString()
            freshTokens[tokenForPath(fullRoot)] = fullRoot
            validRoots.add(rootPath)

            if (results.size >= maxEntries) continue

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
                                results.add(buildEntry(rootPath, dir, isDirectory = true, freshTokens = freshTokens))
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
                            if (ext in LocalPathInputUtils.supportedAudioExtensions || ext == "m3u" || ext == "m3u8") {
                                results.add(buildEntry(rootPath, file, isDirectory = false, freshTokens = freshTokens))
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
        return ScanResult(entries = results, tokens = freshTokens, roots = validRoots)
    }

    private fun buildEntry(
        root: Path,
        target: Path,
        isDirectory: Boolean,
        freshTokens: MutableMap<String, String>,
    ): IndexedLocalPath {
        val fullPath = target.toAbsolutePath().normalize().toString()
        val rel =
            try {
                root.relativize(target).toString()
            } catch (_: Exception) {
                target.fileName?.toString() ?: fullPath
            }
        val name = target.fileName?.toString() ?: rel
        val rawLabel = if (isDirectory) "[Folder] $rel" else rel
        val label = truncateChoice(rawLabel)
        val token = tokenForPath(fullPath)
        freshTokens[token] = fullPath
        val value = if (fullPath.length <= MAX_CHOICE_CHARS) fullPath else token
        return IndexedLocalPath(
            value = value,
            fullPath = fullPath,
            label = label,
            token = token,
            name = name,
            relativePath = rel,
            isDirectory = isDirectory,
        )
    }

    private fun truncateChoice(text: String): String =
        if (text.length <= MAX_CHOICE_CHARS) {
            text
        } else {
            text.take(MAX_CHOICE_CHARS - 3) + "..."
        }

    private fun tokenForPath(fullPath: String): String = "$TOKEN_PREFIX${shortHash(fullPath)}"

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
        const val MAX_SEARCH_LIMIT = 200
        const val CACHE_TTL_MS = 5 * 60 * 1000L
        const val COLD_START_WAIT_MS = 2_000L
        private const val MAX_INDEXED_ENTRIES = 2000
        private const val TOKEN_PREFIX = "local:"
        private const val LIBRARY_ROOT_NAME = "Library"
        private val browseItemComparator =
            Comparator<LibraryItemDto> { a, b ->
                if (a.isDirectory != b.isDirectory) {
                    if (a.isDirectory) -1 else 1
                } else {
                    LocalPathInputUtils.naturalStringComparator.compare(a.name, b.name)
                }
            }
    }
}
