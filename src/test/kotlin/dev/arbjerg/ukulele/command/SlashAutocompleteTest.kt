package dev.arbjerg.ukulele.command

import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager
import com.sedmelluq.discord.lavaplayer.track.AudioTrack
import com.sedmelluq.discord.lavaplayer.track.AudioTrackInfo
import dev.arbjerg.ukulele.api.ScenePresetActivator
import dev.arbjerg.ukulele.audio.Player
import dev.arbjerg.ukulele.audio.PlayerRegistry
import dev.arbjerg.ukulele.audio.local.LocalPathIndexService
import dev.arbjerg.ukulele.config.BotProps
import dev.arbjerg.ukulele.data.GuildPropertiesService
import dev.arbjerg.ukulele.data.ScenePresetEntity
import dev.arbjerg.ukulele.data.ScenePresetService
import dev.arbjerg.ukulele.features.HelpContext
import dev.arbjerg.ukulele.jda.Command
import dev.arbjerg.ukulele.jda.CommandContext
import dev.arbjerg.ukulele.jda.CommandManager
import dev.arbjerg.ukulele.jda.CommandScope
import dev.arbjerg.ukulele.jda.EventHandler
import kotlinx.coroutines.runBlocking
import net.dv8tion.jda.api.entities.Guild
import net.dv8tion.jda.api.entities.Member
import net.dv8tion.jda.api.entities.User
import net.dv8tion.jda.api.events.interaction.command.CommandAutoCompleteInteractionEvent
import net.dv8tion.jda.api.interactions.AutoCompleteQuery
import net.dv8tion.jda.api.requests.restaction.interactions.AutoCompleteCallbackAction
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers.anyList
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import java.nio.file.Files
import java.nio.file.Path
import net.dv8tion.jda.api.interactions.commands.Command as JdaCommand

class SlashAutocompleteTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `buildSlashData enables autoComplete only when opted in`() {
        val skipData = SkipCommand().buildSlashData()
        val pauseData = PauseCommand().buildSlashData()

        assertTrue(skipData.options.single { it.name == "args" }.isAutoComplete)
        assertFalse(pauseData.options.single { it.name == "args" }.isAutoComplete)
    }

    @Test
    fun `EventHandler routes autocomplete to CommandManager and replies empty for non-autocomplete commands`() {
        val beans = CommandContext.Beans(mock(PlayerRegistry::class.java))
        val scope = CommandScope()
        val pauseCmd = PauseCommand()
        var handled = false
        val customAutoCmd =
            object : Command("custom") {
                override val autoComplete: Boolean = true

                override fun onAutoComplete(event: CommandAutoCompleteInteractionEvent) {
                    handled = true
                    event.replyChoices(listOf(JdaCommand.Choice("Choice A", "a"))).queue()
                }

                override suspend fun CommandContext.invoke() {}

                override fun HelpContext.provideHelp() {
                    addDescription("Custom")
                }
            }

        val manager =
            CommandManager(
                contextBeans = beans,
                guildProperties = mock(GuildPropertiesService::class.java),
                botProps = BotProps(),
                commandScope = scope,
                commands = listOf(pauseCmd, customAutoCmd),
            )
        val handler = EventHandler(manager, mock(PlayerRegistry::class.java))

        val (customEvent, customCaptor) = mockAutoCompleteEvent("custom", "args", "")
        handler.onCommandAutoCompleteInteraction(customEvent)
        assertTrue(handled)
        verify(customEvent).replyChoices(customCaptor.capture())
        assertEquals(listOf("Choice A"), customCaptor.value.map { it.name })

        val (pauseEvent, pauseCaptor) = mockAutoCompleteEvent("pause", "args", "")
        handler.onCommandAutoCompleteInteraction(pauseEvent)
        verify(pauseEvent).replyChoices(pauseCaptor.capture())
        assertTrue(pauseCaptor.value.isEmpty())

        scope.destroy()
    }

    @Test
    fun `LocalPathIndexService enforces owner filter, 25-choice cap, 100-char truncation, and token resolution`() {
        val longSubDir = tempDir.resolve("a".repeat(60)).resolve("b".repeat(60))
        Files.createDirectories(longSubDir)
        val deepFile = longSubDir.resolve("ambient_dungeon_loop_track.mp3")
        Files.writeString(deepFile, "dummy")

        for (i in 1..30) {
            Files.writeString(tempDir.resolve("track_$i.mp3"), "dummy")
        }

        val props =
            BotProps(
                ownerId = "owner-1",
                restrictDiscordLocalPathsToOwner = true,
                allowedLocalPaths = listOf(tempDir.toString()),
            )
        val service = LocalPathIndexService(props)
        try {
            service.refreshNow()

            assertTrue(service.suggest("", "not-owner").isEmpty())

            val allChoices = service.suggest("", "owner-1")
            assertEquals(25, allChoices.size)
            assertTrue(allChoices.all { it.name.length <= 100 && it.asString.length <= 100 })

            val deepChoices = service.suggest("ambient_dungeon_loop_track", "owner-1")
            assertEquals(1, deepChoices.size)
            val deepChoice = deepChoices.single()
            assertTrue(deepChoice.name.length <= 100)
            assertTrue(deepChoice.asString.startsWith("local:"))
            assertEquals(deepFile.toAbsolutePath().normalize().toString(), service.resolve(deepChoice.asString))
        } finally {
            service.destroy()
        }
    }

    @Test
    fun `PlayCommand resolves local token via LocalPathIndexService`() {
        val audioFile = tempDir.resolve("c".repeat(105) + ".mp3")
        Files.writeString(audioFile, "dummy")
        val props =
            BotProps(
                ownerId = "owner-1",
                restrictDiscordLocalPathsToOwner = true,
                allowedLocalPaths = listOf(tempDir.toString()),
            )
        val service = LocalPathIndexService(props)
        try {
            service.refreshNow()
            val choice = service.suggest("c", "owner-1").single()
            assertTrue(choice.asString.startsWith("local:"))
            assertEquals(audioFile.toAbsolutePath().normalize().toString(), service.resolve(choice.asString))

            val playCmd =
                PlayCommand(
                    players = mock(PlayerRegistry::class.java),
                    apm = mock(AudioPlayerManager::class.java),
                    botProps = props,
                    queueCommand = mock(QueueCommand::class.java),
                    localPathIndexService = service,
                )
            val (event, captor) = mockAutoCompleteEvent("play", "args", "c", userId = "owner-1")
            playCmd.onAutoComplete(event)
            verify(event).replyChoices(captor.capture())
            assertEquals(1, captor.value.size)
        } finally {
            service.destroy()
        }
    }

    @Test
    fun `SkipCommand autocompletes queued tracks up to 25 choices`() {
        val registry = mock(PlayerRegistry::class.java)
        val player = mock(Player::class.java)
        val tracks =
            (1..30).map { i ->
                mockTrack(title = "Dungeon Theme $i", identifier = "id-$i")
            }
        `when`(registry.getExisting(123L)).thenReturn(player)
        `when`(player.tracks).thenReturn(tracks)

        val skipCmd = SkipCommand(registry)
        val (event, captor) = mockAutoCompleteEvent("skip", "args", "")
        skipCmd.onAutoComplete(event)
        verify(event).replyChoices(captor.capture())
        assertEquals(25, captor.value.size)
        assertEquals("1. Dungeon Theme 1", captor.value.first().name)
        assertEquals("1", captor.value.first().asString)

        val (filteredEvent, filteredCaptor) = mockAutoCompleteEvent("skip", "args", "29")
        skipCmd.onAutoComplete(filteredEvent)
        verify(filteredEvent).replyChoices(filteredCaptor.capture())
        assertEquals(listOf("29"), filteredCaptor.value.map { it.asString })
    }

    @Test
    fun `SeekCommand autocompletes duration-aware presets when seekable track is playing`() {
        val registry = mock(PlayerRegistry::class.java)
        val player = mock(Player::class.java)
        val track: AudioTrack = mockTrack(title = "Boss Battle", durationMs = 240_000L, isSeekable = true)
        `when`(registry.getExisting(123L)).thenReturn(player)
        `when`(player.currentTrack).thenReturn(track)

        val seekCmd = SeekCommand(registry)
        val (event, captor) = mockAutoCompleteEvent("seek", "args", "")
        seekCmd.onAutoComplete(event)
        verify(event).replyChoices(captor.capture())
        assertEquals(
            listOf("00:00", "01:00", "02:00", "03:00", "03:36"),
            captor.value.map { it.asString },
        )

        `when`(player.currentTrack).thenReturn(null)
        val (emptyEvent, emptyCaptor) = mockAutoCompleteEvent("seek", "args", "")
        seekCmd.onAutoComplete(emptyEvent)
        verify(emptyEvent).replyChoices(emptyCaptor.capture())
        assertTrue(emptyCaptor.value.isEmpty())
    }

    @Test
    fun `SceneCommand enables autocomplete, ranks prefix before substring, caps 25, truncates 100, and ignores non-args`() {
        val presetService = mock(ScenePresetService::class.java)
        val activator = mock(ScenePresetActivator::class.java)
        val cmd = SceneCommand(presetService, activator)

        assertTrue(
            cmd
                .buildSlashData()
                .options
                .single { it.name == "args" }
                .isAutoComplete,
        )

        val longName = "Tavern " + "A".repeat(120)
        val presets =
            listOf(
                ScenePresetEntity(id = 1L, guildId = 123L, name = "Old Tavern", tracks = "a"),
                ScenePresetEntity(id = 2L, guildId = 123L, name = "Dark Tavern Basement", tracks = "b"),
                ScenePresetEntity(id = 3L, guildId = 123L, name = "tavern Brawl", tracks = "c"),
                ScenePresetEntity(id = 4L, guildId = 123L, name = longName, tracks = "d"),
                ScenePresetEntity(id = 5L, guildId = 123L, name = "Forest Rain", tracks = "e"),
            ) +
                (1..30).map { i ->
                    ScenePresetEntity(id = 100L + i, guildId = 123L, name = "Tavern Room $i", tracks = "x")
                }
        runBlocking {
            `when`(presetService.listForGuild(123L)).thenReturn(presets)
        }

        val (event, captor) = mockAutoCompleteEvent("scene", "args", "tav")
        cmd.onAutoComplete(event)
        verify(event).replyChoices(captor.capture())

        assertEquals(25, captor.value.size)
        // Prefix matches ("tavern Brawl", longName, "Tavern Room 1"...) come ahead of substring ("Old Tavern", "Dark Tavern Basement")
        assertEquals("tavern Brawl", captor.value[0].name)
        assertEquals(100, captor.value[1].name.length)
        assertEquals(longName.take(100), captor.value[1].asString)
        assertTrue(captor.value.none { it.name == "Forest Rain" })
        assertTrue(captor.value.none { it.name == "Old Tavern" })

        val (otherOptEvent, otherOptCaptor) = mockAutoCompleteEvent("scene", "other", "tav")
        cmd.onAutoComplete(otherOptEvent)
        verify(otherOptEvent).replyChoices(otherOptCaptor.capture())
        assertTrue(otherOptCaptor.value.isEmpty())

        val (noGuildEvent, noGuildCaptor) = mockAutoCompleteEvent("scene", "args", "tav")
        `when`(noGuildEvent.guild).thenReturn(null)
        cmd.onAutoComplete(noGuildEvent)
        verify(noGuildEvent).replyChoices(noGuildCaptor.capture())
        assertTrue(noGuildCaptor.value.isEmpty())
    }

    private fun mockTrack(
        title: String,
        identifier: String = title,
        durationMs: Long = 180_000L,
        isSeekable: Boolean = true,
    ): AudioTrack {
        val track = mock(AudioTrack::class.java)
        val info = AudioTrackInfo(title, "Author", durationMs, identifier, false, identifier)
        `when`(track.info).thenReturn(info)
        `when`(track.duration).thenReturn(durationMs)
        `when`(track.isSeekable).thenReturn(isSeekable)
        return track
    }

    @Suppress("UNCHECKED_CAST")
    private fun mockAutoCompleteEvent(
        commandName: String,
        optionName: String,
        query: String,
        userId: String = "owner-1",
    ): Pair<CommandAutoCompleteInteractionEvent, ArgumentCaptor<List<JdaCommand.Choice>>> {
        val event = mock(CommandAutoCompleteInteractionEvent::class.java)
        val guild = mock(Guild::class.java)
        val member = mock(Member::class.java)
        val user = mock(User::class.java)
        val focused = mock(AutoCompleteQuery::class.java)
        val action = mock(AutoCompleteCallbackAction::class.java)

        `when`(event.name).thenReturn(commandName)
        `when`(event.guild).thenReturn(guild)
        `when`(guild.idLong).thenReturn(123L)
        `when`(event.member).thenReturn(member)
        `when`(event.user).thenReturn(user)
        `when`(user.id).thenReturn(userId)
        `when`(event.focusedOption).thenReturn(focused)
        `when`(focused.name).thenReturn(optionName)
        `when`(focused.value).thenReturn(query)
        `when`(event.replyChoices(anyList())).thenReturn(action)

        val captor = ArgumentCaptor.forClass(List::class.java) as ArgumentCaptor<List<JdaCommand.Choice>>
        return event to captor
    }
}
