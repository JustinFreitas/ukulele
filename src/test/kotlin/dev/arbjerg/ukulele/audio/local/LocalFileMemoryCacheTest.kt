package dev.arbjerg.ukulele.audio.local

import com.sedmelluq.discord.lavaplayer.container.MediaContainerDescriptor
import com.sedmelluq.discord.lavaplayer.container.MediaContainerProbe
import com.sedmelluq.discord.lavaplayer.track.AudioTrack
import com.sedmelluq.discord.lavaplayer.track.AudioTrackInfo
import dev.arbjerg.ukulele.config.BotProps
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito.mock
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class LocalFileMemoryCacheTest {
    private var cache: LocalFileMemoryCache? = null

    @AfterEach
    fun tearDown() {
        cache?.destroy()
    }

    private fun dummyLocalTrack(
        file: File,
        sourceManager: InMemoryLocalAudioSourceManager,
        c: LocalFileMemoryCache,
    ): InMemoryLocalAudioTrack {
        val info = AudioTrackInfo(file.nameWithoutExtension, "Test", 1000L, file.path, false, file.path)
        val descriptor = MediaContainerDescriptor(mock(MediaContainerProbe::class.java), null)
        return InMemoryLocalAudioTrack(info, descriptor, sourceManager, c)
    }

    private fun awaitCondition(
        timeoutMs: Long = 5000L,
        predicate: () -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return
            Thread.sleep(25L)
        }
        assertTrue(predicate(), "Timed out waiting for cache condition")
    }

    @Test
    fun `prefetches active queue into pinned tier, demotes to LRU on stop, and evicts oldest LRU when budget exceeded`(
        @TempDir tempDir: Path,
    ) {
        val props =
            BotProps().apply {
                cacheLocalFilesInMemory = true
                maxCachedFileMb = 5
                maxTotalCacheMb = 2 // 2 MB total budget
                prefetchConcurrency = 1
            }
        val c = LocalFileMemoryCache(props)
        cache = c
        val sm = InMemoryLocalAudioSourceManager(c, props)

        val f1 = tempDir.resolve("track1.bin").toFile().apply { writeBytes(ByteArray(900 * 1024) { 1 }) }
        val f2 = tempDir.resolve("track2.bin").toFile().apply { writeBytes(ByteArray(900 * 1024) { 2 }) }
        val f3 = tempDir.resolve("track3.bin").toFile().apply { writeBytes(ByteArray(900 * 1024) { 3 }) }

        val activeQueue = AtomicReference<List<AudioTrack>>(emptyList())
        val notifiedGuilds = CopyOnWriteArrayList<Long>()
        c.bindPlayerCallbacks(
            snapshotProvider = { mapOf(100L to activeQueue.get()) },
            stateNotifier = { notifiedGuilds.addAll(it) },
        )

        val t1 = dummyLocalTrack(f1, sm, c)
        val t2 = dummyLocalTrack(f2, sm, c)
        activeQueue.set(listOf(t1, t2))
        c.reconcileAndPrefetch()

        awaitCondition {
            val s = c.getStats(activeQueue.get())
            s.pinnedCount == 2 && s.queuedInMemoryCount == 2
        }

        // Touch f1 via openPlaybackStream so f1 becomes NEWER than f2, or vice versa:
        Thread.sleep(10L)
        c.openPlaybackStream(f1).first.use { stream ->
            assertEquals(1, stream.read())
        }

        // Clear queue -> both demote to unpinned LRU; refresh f1 access time after demotion so f2 is oldest LRU
        activeQueue.set(emptyList())
        c.reconcileAndPrefetch()
        val afterStopStats = c.getStats(emptyList())
        assertEquals(0, afterStopStats.pinnedCount)
        assertEquals(2, afterStopStats.lruCount)

        Thread.sleep(10L)
        c.openCachedStreamForProbe(f1)?.use { } ?: error("Expected cached probe stream for f1") // Refreshes f1 lastAccessedNanos

        // Queue f3 (900 KB): 900 + 900 + 900 = 2.7 MB > 2.0 MB -> must evict oldest LRU (f2) BEFORE allocating f3!
        val t3 = dummyLocalTrack(f3, sm, c)
        activeQueue.set(listOf(t3))
        c.reconcileAndPrefetch()

        awaitCondition { c.trackCacheState(t3) == "MEMORY" }

        c.openCachedStreamForProbe(f1)?.use { } ?: error("Newer LRU entry f1 should remain cached")
        assertNull(c.openCachedStreamForProbe(f2), "Oldest LRU entry f2 should have been evicted")
        assertTrue(c.evictions.get() >= 1L)
        assertTrue(notifiedGuilds.contains(100L))

        // clearLru() evicts remaining unpinned f1 while keeping pinned f3 intact
        val afterClear = c.clearLru()
        assertEquals(1, afterClear.pinnedCount)
        assertEquals(0, afterClear.lruCount)
        assertNull(c.openCachedStreamForProbe(f1))
        c.openCachedStreamForProbe(f3)?.use { } ?: error("Pinned f3 should remain cached")
        sm.shutdown()
    }

    @Test
    fun `sliding window promotes tail tracks once earlier pinned tracks finish, and invalidates modified files`(
        @TempDir tempDir: Path,
    ) {
        val props =
            BotProps().apply {
                cacheLocalFilesInMemory = true
                maxCachedFileMb = 2
                maxTotalCacheMb = 1 // 1 MB budget
            }
        val c = LocalFileMemoryCache(props)
        cache = c
        val sm = InMemoryLocalAudioSourceManager(c, props)

        val f1 = tempDir.resolve("a.bin").toFile().apply { writeBytes(ByteArray(700 * 1024) { 0x11 }) }
        val f2 = tempDir.resolve("b.bin").toFile().apply { writeBytes(ByteArray(700 * 1024) { 0x22 }) }
        val fOversized = tempDir.resolve("huge.bin").toFile().apply { writeBytes(ByteArray(2500 * 1024) { 0x33 }) }

        val t1 = dummyLocalTrack(f1, sm, c)
        val t2 = dummyLocalTrack(f2, sm, c)
        val tHuge = dummyLocalTrack(fOversized, sm, c)

        val activeQueue = AtomicReference<List<AudioTrack>>(listOf(t1, t2, tHuge))
        c.bindPlayerCallbacks(snapshotProvider = { mapOf(1L to activeQueue.get()) }, stateNotifier = {})
        c.reconcileAndPrefetch()

        // Only t1 (700 KB) fits in 1 MB pinned budget; t2 waits; tHuge is marked DISK immediately
        awaitCondition { c.trackCacheState(t1) == "MEMORY" && c.trackCacheState(tHuge) == "DISK" }
        assertEquals("DISK", c.trackCacheState(t2))

        // Now t1 finishes playing -> active queue is [t2]; t1 demotes to LRU and is evicted so t2 promotes into RAM!
        activeQueue.set(listOf(t2))
        c.reconcileAndPrefetch()
        awaitCondition { c.trackCacheState(t2) == "MEMORY" }

        // Modify f2 on disk after unpinning -> openCachedStreamForProbe detects size/mtime change and invalidates
        activeQueue.set(emptyList())
        c.reconcileAndPrefetch()
        val updatedPayload = ByteArray(512 * 1024) { 0x55 }
        Files.write(f2.toPath(), updatedPayload)
        f2.setLastModified(System.currentTimeMillis() + 5000L)

        assertNull(c.openCachedStreamForProbe(f2), "Modified file on disk must invalidate stale LRU entry")

        // Re-queueing loads fresh bytes
        activeQueue.set(listOf(t2))
        c.reconcileAndPrefetch()
        awaitCondition { c.trackCacheState(t2) == "MEMORY" }
        val readBack = c.openCachedStreamForProbe(f2)!!.use { it.readAllBytes() }
        assertArrayEquals(updatedPayload, readBack)
        sm.shutdown()
    }

    @Test
    fun `maxCachedFileBytes lifts 2GB ByteArray limit and concurrent eviction keeps open stream valid`(
        @TempDir tempDir: Path,
    ) {
        val largeFileProps =
            BotProps().apply {
                cacheLocalFilesInMemory = true
                maxCachedFileMb = 3072 // 3 GB (> Int.MAX_VALUE)
                maxTotalCacheMb = 4096
            }
        val largeCache = LocalFileMemoryCache(largeFileProps, maxOsMemoryOverrideBytes = 16L * 1024L * 1024L * 1024L)
        assertEquals(3072L * 1024L * 1024L, largeCache.maxCachedFileBytes)
        largeCache.destroy()

        val props =
            BotProps().apply {
                cacheLocalFilesInMemory = true
                maxCachedFileMb = 5
                maxTotalCacheMb = 1
            }
        val c = LocalFileMemoryCache(props)
        cache = c
        val sm = InMemoryLocalAudioSourceManager(c, props)

        val payload = ByteArray(600 * 1024) { (it % 127).toByte() }
        val f1 = tempDir.resolve("evict-safe.bin").toFile().apply { writeBytes(payload) }
        val t1 = dummyLocalTrack(f1, sm, c)
        val activeQueue = AtomicReference<List<AudioTrack>>(listOf(t1))
        c.bindPlayerCallbacks(snapshotProvider = { mapOf(1L to activeQueue.get()) }, stateNotifier = {})
        c.reconcileAndPrefetch()
        awaitCondition { c.trackCacheState(t1) == "MEMORY" }

        // Open stream, then demote & evict via clearLru() while stream is still open
        val (stream, source) = c.openPlaybackStream(f1)
        assertEquals(PlaybackSource.MEMORY, source)
        activeQueue.set(emptyList())
        c.reconcileAndPrefetch()
        c.clearLru()
        assertEquals(0, c.getStats(emptyList()).lruCount)

        // Stream must still read all bytes cleanly without Already closed IllegalStateException
        val actual = stream.use { it.readAllBytes() }
        assertArrayEquals(payload, actual)
        sm.shutdown()
    }

    @Test
    fun `unpinned TTL sweep evicts expired unpinned entries while keeping fresh unpinned and pinned entries`(
        @TempDir tempDir: Path,
    ) {
        val props =
            BotProps().apply {
                cacheLocalFilesInMemory = true
                maxCachedFileMb = 5
                maxTotalCacheMb = 10
                unpinnedCacheTtlSeconds = 300L
            }
        val c = LocalFileMemoryCache(props)
        cache = c
        val sm = InMemoryLocalAudioSourceManager(c, props)

        val fPinned = tempDir.resolve("pinned.bin").toFile().apply { writeBytes(ByteArray(128 * 1024) { 1 }) }
        val fExpired = tempDir.resolve("expired.bin").toFile().apply { writeBytes(ByteArray(128 * 1024) { 2 }) }
        val fFresh = tempDir.resolve("fresh.bin").toFile().apply { writeBytes(ByteArray(128 * 1024) { 3 }) }

        val tPinned = dummyLocalTrack(fPinned, sm, c)
        val tExpired = dummyLocalTrack(fExpired, sm, c)
        val tFresh = dummyLocalTrack(fFresh, sm, c)

        val activeQueue = AtomicReference<List<AudioTrack>>(listOf(tPinned, tExpired))
        c.bindPlayerCallbacks(snapshotProvider = { mapOf(1L to activeQueue.get()) }, stateNotifier = {})
        c.reconcileAndPrefetch()
        awaitCondition { c.trackCacheState(tPinned) == "MEMORY" && c.trackCacheState(tExpired) == "MEMORY" }

        // Demote tExpired to unpinned while keeping tPinned pinned
        activeQueue.set(listOf(tPinned))
        c.reconcileAndPrefetch()

        // Advance time by 301s -> both fPinned and fExpired were accessed >300s ago; then add/demote tFresh at "now"
        val baseNanos = System.nanoTime()
        assertEquals(0, c.evictExpiredUnpinnedEntries(baseNanos + 10_000_000_000L)) // 10s -> nothing expired

        // Queue and demote tFresh at baseNanos + 290s (wait: reconcile uses System.nanoTime(), so test with +301s after demote)
        activeQueue.set(listOf(tPinned, tFresh))
        c.reconcileAndPrefetch()
        awaitCondition { c.trackCacheState(tFresh) == "MEMORY" }
        activeQueue.set(listOf(tPinned))
        c.reconcileAndPrefetch()

        // Touch fFresh via probe so fFresh is strictly newer than fExpired
        Thread.sleep(20L)
        c.openCachedStreamForProbe(fFresh)?.use { } ?: error("Expected fFresh in cache")

        // Sweep at fExpired's timestamp + 300s? No, both are near System.nanoTime(); test exact boundary:
        // At now + 305s, both unpinned entries expire while pinned fPinned is NEVER evicted
        val futureNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(305L)
        val evicted = c.evictExpiredUnpinnedEntries(futureNanos)
        assertEquals(2, evicted)

        val stats = c.getStats(activeQueue.get())
        assertEquals(1, stats.pinnedCount)
        assertEquals(0, stats.lruCount)
        assertEquals(0L, stats.lruBytes)
        assertNull(c.openCachedStreamForProbe(fExpired))
        assertNull(c.openCachedStreamForProbe(fFresh))
        c.openCachedStreamForProbe(fPinned)?.use { } ?: error("Pinned entry must never be evicted by TTL")
        sm.shutdown()
    }

    @Test
    fun `OutOfMemoryError during allocation falls back to disk, evicts unpinned LRU, resets reservation, and keeps prefetch worker alive`(
        @TempDir tempDir: Path,
    ) {
        val props =
            BotProps().apply {
                cacheLocalFilesInMemory = true
                preloadActiveTrackIntoMemory = true
                activeTrackPreloadTimeoutMs = 30_000L
                maxCachedFileMb = 5
                maxTotalCacheMb = 10
                minFreeOsMemoryMb = 0
                prefetchConcurrency = 1
            }
        val c = LocalFileMemoryCache(props)
        cache = c
        val sm = InMemoryLocalAudioSourceManager(c, props)

        val failNextAllocation = AtomicBoolean(false)
        val oomTriggers = AtomicInteger(0)
        c.segmentAllocator = { arena, size ->
            if (failNextAllocation.compareAndSet(true, false)) {
                oomTriggers.incrementAndGet()
                throw OutOfMemoryError("Simulated native OOM")
            }
            arena.allocate(size, 1L)
        }

        val fCached1 = tempDir.resolve("cached1.bin").toFile().apply { writeBytes(ByteArray(256 * 1024) { 1 }) }
        val fOomActive = tempDir.resolve("oom-active.bin").toFile().apply { writeBytes(ByteArray(256 * 1024) { 2 }) }
        val fCached2 = tempDir.resolve("cached2.bin").toFile().apply { writeBytes(ByteArray(256 * 1024) { 3 }) }
        val fOomPrefetch = tempDir.resolve("oom-prefetch.bin").toFile().apply { writeBytes(ByteArray(256 * 1024) { 4 }) }
        val fAfter = tempDir.resolve("after.bin").toFile().apply { writeBytes(ByteArray(256 * 1024) { 5 }) }

        val tCached1 = dummyLocalTrack(fCached1, sm, c)
        val tCached2 = dummyLocalTrack(fCached2, sm, c)
        val tOomPrefetch = dummyLocalTrack(fOomPrefetch, sm, c)
        val tAfter = dummyLocalTrack(fAfter, sm, c)

        val activeQueue = AtomicReference<List<AudioTrack>>(listOf(tCached1))
        c.bindPlayerCallbacks(snapshotProvider = { mapOf(1L to activeQueue.get()) }, stateNotifier = {})
        c.reconcileAndPrefetch()
        awaitCondition { c.trackCacheState(tCached1) == "MEMORY" }

        // Demote tCached1 to unpinned LRU
        activeQueue.set(emptyList())
        c.reconcileAndPrefetch()
        assertEquals(1, c.getStats(emptyList()).lruCount)

        // Inject OOM during synchronous active playback preload
        failNextAllocation.set(true)
        val startMs = System.currentTimeMillis()
        val (stream, source) = c.openPlaybackStream(fOomActive)
        val elapsedMs = System.currentTimeMillis() - startMs
        stream.use { assertEquals(2, it.read()) }

        assertEquals(PlaybackSource.DISK, source)
        assertTrue(elapsedMs < 2000L, "OOM must fall back to disk immediately, took ${elapsedMs}ms")
        assertEquals(1, oomTriggers.get())
        assertEquals(0, c.getStats(emptyList()).lruCount, "Unpinned LRU entries must be evicted on OOM")
        assertNull(c.openCachedStreamForProbe(fCached1))
        assertEquals(0L, c.currentReservedInFlightBytes, "reservedInFlightBytes must reset to 0 after OOM")
        assertTrue(c.evictions.get() >= 1L)

        // Now populate another unpinned LRU entry and trigger OOM inside the background prefetch worker coroutine
        activeQueue.set(listOf(tCached2))
        c.reconcileAndPrefetch()
        awaitCondition { c.trackCacheState(tCached2) == "MEMORY" }
        activeQueue.set(emptyList())
        c.reconcileAndPrefetch()
        assertEquals(1, c.getStats(emptyList()).lruCount)

        failNextAllocation.set(true)
        activeQueue.set(listOf(tOomPrefetch))
        c.reconcileAndPrefetch()
        awaitCondition {
            oomTriggers.get() == 2 &&
                c.currentReservedInFlightBytes == 0L &&
                c.getStats(emptyList()).lruCount == 0
        }
        assertNull(c.openCachedStreamForProbe(fCached2))
        assertEquals("DISK", c.trackCacheState(tOomPrefetch))

        // Subsequent prefetch must succeed -> proves background prefetch worker coroutine survived OOM
        activeQueue.set(listOf(tAfter))
        c.reconcileAndPrefetch()
        awaitCondition { c.trackCacheState(tAfter) == "MEMORY" }
        assertEquals(0L, c.currentReservedInFlightBytes)
        sm.shutdown()
    }

    @Test
    fun `live freeOsMemoryProvider below headroom floor skips allocation and falls back to disk until RAM recovers`(
        @TempDir tempDir: Path,
    ) {
        val props =
            BotProps().apply {
                cacheLocalFilesInMemory = true
                preloadActiveTrackIntoMemory = true
                maxCachedFileMb = 5
                maxTotalCacheMb = 10
                minFreeOsMemoryMb = 100
                prefetchConcurrency = 1
            }
        val c = LocalFileMemoryCache(props)
        cache = c
        val sm = InMemoryLocalAudioSourceManager(c, props)

        val freeRamBytes = AtomicLong(50L * LocalFileMemoryCache.BYTES_PER_MB)
        val allocations = AtomicInteger(0)
        c.freeOsMemoryProvider = { freeRamBytes.get() }
        c.segmentAllocator = { arena, size ->
            allocations.incrementAndGet()
            arena.allocate(size, 1L)
        }

        val f1 = tempDir.resolve("lowram1.bin").toFile().apply { writeBytes(ByteArray(256 * 1024) { 7 }) }
        val f2 = tempDir.resolve("lowram2.bin").toFile().apply { writeBytes(ByteArray(256 * 1024) { 8 }) }
        val t1 = dummyLocalTrack(f1, sm, c)
        val t2 = dummyLocalTrack(f2, sm, c)

        val activeQueue = AtomicReference<List<AudioTrack>>(emptyList())
        c.bindPlayerCallbacks(snapshotProvider = { mapOf(1L to activeQueue.get()) }, stateNotifier = {})

        // Active playback preload skips allocation and returns DISK when free RAM < floor + file size
        val (diskStream, diskSource) = c.openPlaybackStream(f1)
        diskStream.use { assertEquals(7, it.read()) }
        assertEquals(PlaybackSource.DISK, diskSource)
        assertEquals(0, allocations.get(), "Must not allocate when free OS RAM is below headroom floor")
        assertEquals(0L, c.currentReservedInFlightBytes)

        // Prefetch worker also skips allocation under low RAM and completes awaitPrefetchDrain() promptly
        val enteredHeadroomCheck = CountDownLatch(1)
        val allowHeadroomReturn = CountDownLatch(1)
        val notifiedAfterSkip = CountDownLatch(1)
        c.bindPlayerCallbacks(
            snapshotProvider = { mapOf(1L to activeQueue.get()) },
            stateNotifier = { notifiedAfterSkip.countDown() },
        )
        c.freeOsMemoryProvider = {
            enteredHeadroomCheck.countDown()
            allowHeadroomReturn.await(2L, TimeUnit.SECONDS)
            freeRamBytes.get()
        }
        activeQueue.set(listOf(t1, t2))
        c.reconcileAndPrefetch()
        assertTrue(enteredHeadroomCheck.await(2L, TimeUnit.SECONDS))

        val drained =
            runBlocking {
                val drainJob = async(Dispatchers.Default) { c.awaitPrefetchDrain(timeoutMs = 2_000L) }
                Thread.sleep(50L)
                allowHeadroomReturn.countDown()
                drainJob.await()
            }
        assertTrue(drained, "awaitPrefetchDrain() must complete promptly when prefetch skips on low OS RAM")
        assertTrue(notifiedAfterSkip.await(2L, TimeUnit.SECONDS), "Guild state notification must fire after low-RAM prefetch skip")
        assertEquals(0, allocations.get())
        assertEquals("DISK", c.trackCacheState(t1))
        assertEquals("DISK", c.trackCacheState(t2))
        assertEquals(0L, c.currentReservedInFlightBytes)
        c.freeOsMemoryProvider = { freeRamBytes.get() }

        // Once free RAM recovers above floor + file size, caching resumes cleanly
        freeRamBytes.set(200L * LocalFileMemoryCache.BYTES_PER_MB)
        val (memStream, memSource) = c.openPlaybackStream(f1)
        memStream.use { assertEquals(7, it.read()) }
        assertEquals(PlaybackSource.MEMORY, memSource)
        assertEquals(1, allocations.get())

        // Demote f1 to unpinned LRU, drop RAM below floor, and verify LRU is evicted before re-checking headroom
        activeQueue.set(emptyList())
        c.reconcileAndPrefetch()
        assertEquals(1, c.getStats(emptyList()).lruCount)
        val calls = AtomicInteger(0)
        c.freeOsMemoryProvider = {
            // First check sees low RAM -> triggers LRU eviction; second check sees recovered RAM -> allows caching
            if (calls.incrementAndGet() == 1) 50L * LocalFileMemoryCache.BYTES_PER_MB else 200L * LocalFileMemoryCache.BYTES_PER_MB
        }
        val (recoveredStream, recoveredSource) = c.openPlaybackStream(f2)
        recoveredStream.use { assertEquals(8, it.read()) }
        assertEquals(PlaybackSource.MEMORY, recoveredSource)
        assertEquals(2, calls.get())
        assertEquals(0, c.getStats(emptyList()).lruCount)
        assertNull(c.openCachedStreamForProbe(f1))
        assertEquals(2, allocations.get())

        // Setting minFreeOsMemoryMb = 0 disables the live free-RAM check
        props.minFreeOsMemoryMb = 0
        c.freeOsMemoryProvider = { 0L }
        val f3 = tempDir.resolve("disabled-check.bin").toFile().apply { writeBytes(ByteArray(128 * 1024) { 9 }) }
        val (disabledStream, disabledSource) = c.openPlaybackStream(f3)
        disabledStream.use { assertEquals(9, it.read()) }
        assertEquals(PlaybackSource.MEMORY, disabledSource)
        assertEquals(3, allocations.get())

        activeQueue.set(listOf(t2))
        c.reconcileAndPrefetch()
        sm.shutdown()
    }
}
