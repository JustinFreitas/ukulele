package dev.arbjerg.ukulele.api

import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager
import dev.arbjerg.ukulele.audio.AudioLoadOutcome
import dev.arbjerg.ukulele.audio.awaitLoadItem
import dev.arbjerg.ukulele.audio.local.LocalPathIndexService
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/api")
class LibraryController(
    private val apm: AudioPlayerManager,
    @Autowired(required = false) private val localPathIndexService: LocalPathIndexService? = null,
) {
    private val log = LoggerFactory.getLogger(LibraryController::class.java)

    @GetMapping("/library/search")
    fun searchLibrary(
        @RequestParam(name = "q", required = false, defaultValue = "") query: String,
        @RequestParam(name = "offset", required = false, defaultValue = "0") offset: Int,
        @RequestParam(name = "limit", required = false, defaultValue = "50") limit: Int,
    ): LibrarySearchResponseDto {
        val safeOffset = offset.coerceAtLeast(0)
        val safeLimit = limit.coerceIn(1, LocalPathIndexService.MAX_SEARCH_LIMIT)
        return localPathIndexService?.search(query, safeOffset, safeLimit)
            ?: LibrarySearchResponseDto(
                items = emptyList(),
                total = 0,
                offset = safeOffset,
                limit = safeLimit,
                hasMore = false,
                indexedCount = 0,
            )
    }

    @GetMapping("/library/browse")
    fun browseLibrary(
        @RequestParam(name = "parent", required = false, defaultValue = "") parent: String,
    ): LibraryBrowseResponseDto =
        localPathIndexService?.browse(parent)
            ?: LibraryBrowseResponseDto(
                parentToken = "",
                parentName = "Library",
                breadcrumbs = listOf(LibraryBreadcrumbDto("", "Library")),
                items = emptyList(),
                indexedCount = 0,
            )

    @GetMapping("/search")
    suspend fun searchRemote(
        @RequestParam(name = "q", required = false, defaultValue = "") query: String,
        @RequestParam(name = "limit", required = false, defaultValue = "5") limit: Int,
    ): List<SearchResultDto> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()
        val safeLimit = limit.coerceIn(1, MAX_REMOTE_SEARCH_LIMIT)
        val outcome =
            apm.awaitLoadItem(
                source = "ytsearch:$trimmed",
                orderingKey = Any(),
                timeoutMs = REMOTE_SEARCH_TIMEOUT_MS,
            )
        return when (outcome) {
            is AudioLoadOutcome.Playlist -> {
                outcome.playlist.tracks.take(safeLimit).map { track ->
                    SearchResultDto(
                        title = track.info.title ?: "",
                        author = track.info.author ?: "",
                        uri = track.info.uri ?: track.identifier,
                        duration = track.duration,
                    )
                }
            }

            is AudioLoadOutcome.Track -> {
                val track = outcome.track
                listOf(
                    SearchResultDto(
                        title = track.info.title ?: "",
                        author = track.info.author ?: "",
                        uri = track.info.uri ?: track.identifier,
                        duration = track.duration,
                    ),
                )
            }

            AudioLoadOutcome.NoMatch -> {
                emptyList()
            }

            is AudioLoadOutcome.Failed -> {
                log.warn("Remote search failed for query '{}'", trimmed, outcome.exception)
                emptyList()
            }

            AudioLoadOutcome.TimedOut -> {
                log.warn("Remote search timed out for query '{}'", trimmed)
                emptyList()
            }
        }
    }

    companion object {
        const val MAX_REMOTE_SEARCH_LIMIT = 10
        private const val REMOTE_SEARCH_TIMEOUT_MS = 15_000L
    }
}
