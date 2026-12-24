package dev.arbjerg.ukulele.audio.local

import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager
import com.sedmelluq.discord.lavaplayer.tools.FriendlyException
import com.sedmelluq.discord.lavaplayer.track.AudioReference
import dev.arbjerg.ukulele.config.BotProps
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito.mock
import java.nio.file.Files
import java.nio.file.Path

class M3uPlaylistTest {
    @TempDir
    lateinit var tempDir: Path

    private var cache: LocalFileMemoryCache? = null

    @AfterEach
    fun tearDown() {
        cache?.destroy()
    }

    private fun newManager(
        allowedRoot: Path,
        maxFolderTracks: Int = 500,
    ): InMemoryLocalAudioSourceManager {
        val props =
            BotProps(
                cacheLocalFilesInMemory = false,
                allowedLocalPaths = listOf(allowedRoot.toString()),
                maxFolderTracks = maxFolderTracks,
            )
        val localCache = LocalFileMemoryCache(props)
        cache = localCache
        return InMemoryLocalAudioSourceManager(localCache, props)
    }

    @Test
    fun `parseAndValidateM3u resolves relative paths, strips BOM and comments, and rejects traversal per entry`() {
        val allowed = tempDir.resolve("allowed")
        val sub = allowed.resolve("playlists")
        val outside = tempDir.resolve("outside")
        Files.createDirectories(sub)
        Files.createDirectories(outside)

        val valid1 = allowed.resolve("a.mp3")
        val valid2 = sub.resolve("b.mp3")
        val secret = outside.resolve("secret.mp3")
        val nested = sub.resolve("other.m3u8")
        Files.writeString(valid1, "dummy")
        Files.writeString(valid2, "dummy")
        Files.writeString(secret, "secret")
        Files.writeString(nested, "b.mp3")

        val playlist = sub.resolve("session.m3u8")
        val content =
            listOf(
                "\uFEFF#EXTM3U",
                "#EXTINF:120,Track A",
                "../a.mp3",
                "b.mp3",
                "../../outside/secret.mp3",
                secret.toAbsolutePath().toString(),
                "\\\\.\\C:\\device.mp3",
                "other.m3u8",
                "https://example.com/remote.mp3",
                "",
            ).joinToString("\n")
        Files.writeString(playlist, content)

        val manager = newManager(allowed)
        try {
            val result = manager.parseAndValidateM3u(playlist)
            assertEquals(
                listOf(valid1.toAbsolutePath().normalize(), valid2.toAbsolutePath().normalize()),
                result.allowedFiles,
            )
            assertEquals(4, result.rejectedEntries.size)
            assertTrue(result.rejectedEntries.contains("../../outside/secret.mp3"))
            assertTrue(result.rejectedEntries.contains(secret.toAbsolutePath().toString()))
            assertTrue(result.rejectedEntries.contains("\\\\.\\C:\\device.mp3"))
            assertTrue(result.rejectedEntries.contains("https://example.com/remote.mp3"))
        } finally {
            manager.shutdown()
        }
    }

    @Test
    fun `parseAndValidateM3u respects maxFolderTracks cap`() {
        val allowed = tempDir.resolve("music")
        Files.createDirectories(allowed)
        val playlist = allowed.resolve("capped.m3u")
        Files.writeString(
            playlist,
            (1..10).joinToString("\n") { "song_$it.mp3" },
        )

        val manager = newManager(allowed, maxFolderTracks = 3)
        try {
            val result = manager.parseAndValidateM3u(playlist)
            assertEquals(3, result.allowedFiles.size)
            assertEquals(
                listOf("song_1.mp3", "song_2.mp3", "song_3.mp3"),
                result.allowedFiles.map { it.fileName.toString() },
            )
        } finally {
            manager.shutdown()
        }
    }

    @Test
    fun `loadItem throws FriendlyException when all m3u8 entries are rejected by path policy`() {
        val allowed = tempDir.resolve("allowed")
        val outside = tempDir.resolve("outside")
        Files.createDirectories(allowed)
        Files.createDirectories(outside)
        Files.writeString(outside.resolve("blocked.mp3"), "secret")

        val playlist = allowed.resolve("evil.m3u8")
        Files.writeString(playlist, "#EXTM3U\n../outside/blocked.mp3\n")

        val manager = newManager(allowed)
        try {
            val ex =
                assertThrows(FriendlyException::class.java) {
                    manager.loadItem(mock(AudioPlayerManager::class.java), AudioReference(playlist.toString(), null))
                }
            assertTrue(ex.message!!.contains("rejected"))
        } finally {
            manager.shutdown()
        }
    }
}
