package dev.arbjerg.ukulele.api

import jakarta.servlet.Filter
import jakarta.servlet.FilterChain
import jakarta.servlet.ServletRequest
import jakarta.servlet.ServletResponse
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.stereotype.Component
import java.net.URI

@Component
class SecurityHeaderFilter : Filter {
    override fun doFilter(
        request: ServletRequest,
        response: ServletResponse,
        chain: FilterChain,
    ) {
        val req = request as? HttpServletRequest
        val res = response as HttpServletResponse
        val path = req?.let { normalizePath(it) }

        val csp =
            if (path == null || isApiOrActuatorPath(path)) {
                API_CSP
            } else {
                UI_CSP
            }

        res.setHeader("X-Content-Type-Options", "nosniff")
        res.setHeader("X-Frame-Options", "DENY")
        res.setHeader("Content-Security-Policy", csp)
        res.setHeader("Strict-Transport-Security", "max-age=31536000; includeSubDomains")
        res.setHeader("X-XSS-Protection", "0") // Modern browsers don't use this, 0 disables it for security
        chain.doFilter(request, response)
    }

    private fun isApiOrActuatorPath(path: String): Boolean =
        path == "/api" ||
            path.startsWith("/api/") ||
            path == "/actuator" ||
            path.startsWith("/actuator/")

    private fun normalizePath(req: HttpServletRequest): String {
        val raw =
            req.servletPath?.takeIf { it.isNotEmpty() }
                ?: req.requestURI?.removePrefix(req.contextPath.orEmpty())
                ?: ""
        val withoutParams =
            raw
                .split("/")
                .joinToString("/") { it.substringBefore(";") }
                .replace(MULTI_SLASH_REGEX, "/")
        val safePath = if (withoutParams.startsWith("/")) withoutParams else "/$withoutParams"
        val normalized =
            runCatching { URI("http", "localhost", safePath, null).normalize().path ?: safePath }
                .getOrDefault(safePath)
        return if (normalized.length > 1) normalized.trimEnd('/') else normalized
    }

    companion object {
        private val MULTI_SLASH_REGEX = Regex("/+")
        const val API_CSP = "default-src 'none'; frame-ancestors 'none'"
        const val UI_CSP =
            "default-src 'self'; " +
                "script-src 'self' 'sha256-67fhrP0+BkBqmgGGXTtgiVO/9EQs3QruYNU/7fnRkI8='; " +
                "style-src 'self' 'unsafe-inline'; " +
                "img-src 'self' data: blob:; " +
                "font-src 'self' data:; " +
                "connect-src 'self' ws: wss:; " +
                "frame-ancestors 'none'"
    }
}
