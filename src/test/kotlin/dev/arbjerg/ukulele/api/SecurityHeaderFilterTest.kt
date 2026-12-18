package dev.arbjerg.ukulele.api

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockFilterChain
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse

class SecurityHeaderFilterTest {
    private val filter = SecurityHeaderFilter()

    @Test
    fun `api and actuator paths receive strict default-src none CSP`() {
        for (path in listOf("/api/diagnostics", "/api/player/123", "/actuator/health", "/api;v=1/diagnostics")) {
            val req = MockHttpServletRequest("GET", path).apply { servletPath = path }
            val res = MockHttpServletResponse()
            filter.doFilter(req, res, MockFilterChain())

            assertEquals(SecurityHeaderFilter.API_CSP, res.getHeader("Content-Security-Policy"), "Unexpected CSP for $path")
            assertEquals("nosniff", res.getHeader("X-Content-Type-Options"))
            assertEquals("DENY", res.getHeader("X-Frame-Options"))
        }
    }

    @Test
    fun `static UI paths receive Expo-compatible CSP with hydration SHA-256`() {
        for (path in listOf("/", "/index.html", "/_expo/static/js/web/app.js")) {
            val req = MockHttpServletRequest("GET", path).apply { servletPath = path }
            val res = MockHttpServletResponse()
            filter.doFilter(req, res, MockFilterChain())

            assertEquals(SecurityHeaderFilter.UI_CSP, res.getHeader("Content-Security-Policy"), "Unexpected CSP for $path")
            assertEquals("nosniff", res.getHeader("X-Content-Type-Options"))
            assertEquals("DENY", res.getHeader("X-Frame-Options"))
        }
    }
}
