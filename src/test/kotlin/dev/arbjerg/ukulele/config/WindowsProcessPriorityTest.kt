package dev.arbjerg.ukulele.config

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS

class WindowsProcessPriorityTest {
    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `elevateToAboveNormal sets Windows process priority class to AboveNormal`() {
        assertTrue(WindowsProcessPriority.elevateToAboveNormal())
        assertEquals(
            WindowsProcessPriority.ABOVE_NORMAL_PRIORITY_CLASS,
            WindowsProcessPriority.currentPriorityClass(),
        )
    }
}
