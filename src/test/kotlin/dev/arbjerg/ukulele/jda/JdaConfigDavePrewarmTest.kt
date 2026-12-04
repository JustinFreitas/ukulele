package dev.arbjerg.ukulele.jda

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class JdaConfigDavePrewarmTest {
    @Test
    fun `prewarmDave loads libdave and initializes logger without throwing`() {
        val version = JdaConfig().prewarmDave()
        assertTrue(version == null || version > 0)
    }
}
