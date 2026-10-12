package readapi.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Security headers on every response, and no caching of API answers, which change as news
 * arrives. The dead-letters page shows third-party record text, so it is locked down (the
 * website, newsreel-web, sets its own headers):
 * <ul>
 *   <li>{@code Content-Security-Policy}: scripts, styles and requests from this origin only.
 *       The page keeps its CSS and JS in files, never inline, so no {@code 'unsafe-inline'}
 *       is needed; nothing can be framed, embedded or submitted elsewhere;</li>
 *   <li>no MIME sniffing, no framing (also for browsers without CSP), no referrer sent to
 *       the news sites the page links to, and no access to device APIs.</li>
 * </ul>
 * HSTS belongs to the TLS reverse proxy in front of this service, which serves HTTPS.
 */
@Component
class ResponseHeadersFilter extends OncePerRequestFilter {

    static final String CONTENT_SECURITY_POLICY = String.join("; ",
            "default-src 'self'",
            "script-src 'self'",
            "style-src 'self'",
            "img-src 'self'",
            "connect-src 'self'",
            "object-src 'none'",
            "base-uri 'none'",
            "form-action 'none'",
            "frame-ancestors 'none'");

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        response.setHeader("Content-Security-Policy", CONTENT_SECURITY_POLICY);
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("X-Frame-Options", "DENY");
        response.setHeader("Referrer-Policy", "no-referrer");
        response.setHeader("Permissions-Policy", "camera=(), microphone=(), geolocation=(), interest-cohort=()");
        response.setHeader("Cross-Origin-Opener-Policy", "same-origin");
        if (request.getRequestURI().startsWith("/api/")) response.setHeader("Cache-Control", "no-store");
        chain.doFilter(request, response);
    }
}
