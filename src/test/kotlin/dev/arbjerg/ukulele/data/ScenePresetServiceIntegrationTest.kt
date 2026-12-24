package dev.arbjerg.ukulele.data

import dev.arbjerg.ukulele.api.ScenePresetRequest
import io.r2dbc.h2.H2ConnectionConfiguration
import io.r2dbc.h2.H2ConnectionFactory
import kotlinx.coroutines.runBlocking
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.data.r2dbc.core.R2dbcEntityTemplate
import org.springframework.data.r2dbc.repository.support.R2dbcRepositoryFactory
import java.nio.file.Path

class ScenePresetServiceIntegrationTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `Flyway V6 migrates cleanly and ScenePresetService supports full H2 R2DBC CRUD`() =
        runBlocking {
            val dbPath = tempDir.resolve("test-presets").toAbsolutePath().toString()
            val flyway =
                Flyway
                    .configure()
                    .dataSource("jdbc:h2:$dbPath;DATABASE_TO_UPPER=false", "", "")
                    .load()
            val migrationResult = flyway.migrate()
            assertTrue(migrationResult.migrationsExecuted >= 6)

            val connectionFactory =
                H2ConnectionFactory(
                    H2ConnectionConfiguration
                        .builder()
                        .file("$dbPath;DATABASE_TO_UPPER=false")
                        .build(),
                )
            val template = R2dbcEntityTemplate(connectionFactory)
            val repo = R2dbcRepositoryFactory(template).getRepository(ScenePresetRepository::class.java)
            val service = ScenePresetService(repo)
            var nowMs = 1_000L
            service.clockMillis = { nowMs }

            // Create two presets for guild 100 and one for guild 200
            val tavern =
                service.upsert(
                    100L,
                    ScenePresetRequest(
                        name = "Tavern",
                        tracks = "local:aaa|https://example.com/lute",
                        volume = 450,
                        repeatTrack = false,
                        queueLooping = true,
                        trackFade = true,
                        isDucked = false,
                    ),
                )
            assertNotNull(tavern.id)
            assertEquals(1_000L, tavern.updatedAt)

            nowMs = 2_000L
            val combat =
                service.upsert(
                    100L,
                    ScenePresetRequest(
                        name = "Combat",
                        tracks = "https://example.com/drums",
                        volume = 800,
                        repeatTrack = true,
                        queueLooping = false,
                        trackFade = false,
                        isDucked = true,
                    ),
                )
            service.upsert(
                200L,
                ScenePresetRequest(
                    name = "Other Guild",
                    tracks = "https://example.com/other",
                ),
            )

            // Sorted listing scoped to guild 100
            val list = service.listForGuild(100L)
            assertEquals(listOf("Combat", "Tavern"), list.map { it.name })

            // Case-insensitive upsert updates existing row without changing id
            nowMs = 3_000L
            val upserted =
                service.upsert(
                    100L,
                    ScenePresetRequest(
                        name = "tavern",
                        tracks = "local:bbb",
                        volume = 600,
                        isDucked = true,
                    ),
                )
            assertEquals(tavern.id, upserted.id)
            assertEquals("local:bbb", upserted.tracks)
            assertEquals(600, upserted.volume)
            assertTrue(upserted.isDucked)
            assertEquals(3_000L, upserted.updatedAt)
            assertEquals(2, service.listForGuild(100L).size)

            // Case-insensitive findByName
            assertEquals(tavern.id, service.findByName(100L, "TAVERN")?.id)
            assertNull(service.findByName(200L, "Tavern"))

            // Renaming combat to collide case-insensitively with tavern must be rejected
            org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException::class.java) {
                runBlocking {
                    service.update(100L, combat.id!!, ScenePresetRequest(name = "TAVERN", tracks = "x"))
                }
            }

            // Update scoped to guild
            assertNull(service.update(200L, tavern.id!!, ScenePresetRequest(name = "Hijack", tracks = "x")))
            nowMs = 4_000L
            val updated =
                service.update(
                    100L,
                    combat.id!!,
                    ScenePresetRequest(name = "Boss Battle", tracks = "https://example.com/boss", volume = 900),
                )
            assertEquals("Boss Battle", updated?.name)
            assertEquals(900, updated?.volume)
            assertEquals(4_000L, updated?.updatedAt)

            // Delete scoped to guild
            val tavernId = requireNotNull(tavern.id)
            assertFalse(service.delete(200L, tavernId))
            assertTrue(service.delete(100L, tavernId))
            assertNull(service.findById(100L, tavernId))
            assertEquals(listOf("Boss Battle"), service.listForGuild(100L).map { it.name })
        }
}
