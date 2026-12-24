package dev.arbjerg.ukulele.api

import dev.arbjerg.ukulele.config.BotProps
import jakarta.servlet.FilterChain
import jakarta.servlet.ServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.messaging.simp.SimpMessagingTemplate

class ApiSecurityAndPublisherTest {
    @Test
    fun `SecurityHeaderFilter sets all expected security headers and continues chain`() {
        val filter = SecurityHeaderFilter()
        val req = mock(ServletRequest::class.java)
        val res = mock(HttpServletResponse::class.java)
        val chain = mock(FilterChain::class.java)

        filter.doFilter(req, res, chain)

        verify(res).setHeader("X-Content-Type-Options", "nosniff")
        verify(res).setHeader("X-Frame-Options", "DENY")
        verify(res).setHeader("Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'")
        verify(res).setHeader("Strict-Transport-Security", "max-age=31536000; includeSubDomains")
        verify(res).setHeader("X-XSS-Protection", "0")
        verify(chain).doFilter(req, res)
    }

    @Test
    fun `ConfigController exposes useWebsockets from BotProps`() {
        val controller = ConfigController(BotProps(useWebsockets = true))
        val dto = controller.getConfig()
        assertTrue(dto.useWebsockets)
        assertEquals(1000L, dto.pollIntervalFast)
        assertEquals(5000L, dto.pollIntervalSlow)
    }

    @Test
    fun `SecurityController returns unauthorized count and resets`() {
        val securityService = mock(SecurityService::class.java)
        `when`(securityService.getUnauthorizedCount()).thenReturn(7L)
        val controller = SecurityController(securityService)

        assertEquals(mapOf("unauthorizedAttempts" to 7L), controller.getStats())
        controller.resetStats()
        verify(securityService).resetUnauthorized()
    }

    @Test
    fun `PlayerEventPublisher sends only when useWebsockets is true`() {
        val template = mock(SimpMessagingTemplate::class.java)
        val status = mock(PlayerStatusDto::class.java)

        PlayerEventPublisher(template, BotProps(useWebsockets = false)).publishUpdate("123", status)
        verify(template, never()).convertAndSend("/topic/player/123", status)

        PlayerEventPublisher(template, BotProps(useWebsockets = true)).publishUpdate("123", status)
        verify(template).convertAndSend("/topic/player/123", status)

        val event =
            PlayerEventDto(
                id = "evt-1",
                code = "LOAD_FAILED",
                source = "https://example.com/bad",
                message = "Boom",
                timestampMs = 1000L,
            )
        PlayerEventPublisher(template, BotProps(useWebsockets = false)).publishEvent("123", event)
        verify(template, never()).convertAndSend("/topic/player/123/events", event)

        PlayerEventPublisher(template, BotProps(useWebsockets = true)).publishEvent("123", event)
        verify(template).convertAndSend("/topic/player/123/events", event)
    }
}
