package dev.arbjerg.ukulele.audio.local

import com.sedmelluq.discord.lavaplayer.tools.io.SeekableInputStream
import com.sedmelluq.discord.lavaplayer.track.info.AudioTrackInfoProvider
import java.io.IOException
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.util.Objects
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Reference-counted off-heap [MemorySegment] backed by a shared [Arena].
 *
 * Initialized with `refCount = 1` (held by [LocalFileMemoryCache]). Active [MemorySegmentSeekableInputStream]
 * readers acquire an additional reference under `cacheLock` and release it in `close()`, so evicting
 * an entry while a stream is open never closes the underlying [Arena] prematurely.
 */
class SharedMemoryBlock(
    val arena: Arena,
    val segment: MemorySegment,
    val length: Long,
) {
    private val refCount = AtomicInteger(1)

    val isClosed: Boolean
        get() = refCount.get() <= 0

    fun acquire(): Boolean {
        while (true) {
            val current = refCount.get()
            if (current <= 0) return false
            if (refCount.compareAndSet(current, current + 1)) return true
        }
    }

    fun release() {
        if (refCount.decrementAndGet() == 0) {
            arena.close()
        }
    }
}

/**
 * Off-heap [SeekableInputStream] backed by a ref-counted [SharedMemoryBlock].
 *
 * Supports files larger than 2 GB (`Long` offsets) and safely holds a lease on [block] until [close].
 */
class MemorySegmentSeekableInputStream(
    private val block: SharedMemoryBlock,
) : SeekableInputStream(block.length, 0L) {
    private var position: Long = 0L
    private val closed = AtomicBoolean(false)

    override fun read(): Int {
        if (position >= block.length) {
            return -1
        }
        val value = block.segment.get(ValueLayout.JAVA_BYTE, position).toInt() and 0xFF
        position++
        return value
    }

    override fun read(
        b: ByteArray,
        off: Int,
        len: Int,
    ): Int {
        Objects.checkFromIndexSize(off, len, b.size)
        if (len == 0) {
            return 0
        }
        if (position >= block.length) {
            return -1
        }
        val toRead = minOf(len.toLong(), block.length - position).toInt()
        MemorySegment.copy(block.segment, ValueLayout.JAVA_BYTE, position, b, off, toRead)
        position += toRead
        return toRead
    }

    override fun skip(n: Long): Long {
        if (n <= 0L || position >= block.length) {
            return 0L
        }
        val skipped = minOf(n, block.length - position)
        position += skipped
        return skipped
    }

    override fun available(): Int = (block.length - position).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()

    override fun markSupported(): Boolean = false

    @Synchronized
    override fun reset(): Unit = throw IOException("mark/reset not supported")

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            block.release()
        }
    }

    override fun getPosition(): Long = position

    override fun canSeekHard(): Boolean = true

    override fun seekHard(position: Long) {
        if (position < 0L) {
            throw IOException("Cannot seek to negative position: $position")
        }
        this.position = position.coerceAtMost(block.length)
    }

    override fun getTrackInfoProviders(): List<AudioTrackInfoProvider> = emptyList()
}
