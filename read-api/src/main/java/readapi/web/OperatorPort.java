package readapi.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.catalina.connector.Connector;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * The operator port (ADR-0059): a second connector, 8082 by default, for the pages only an
 * operator should see. Today that's the dead letters, whose payloads and stack traces must
 * never reach the public port (8080), the only one a reverse proxy would forward.
 *
 * On the public port, operator paths answer 404, exactly like a path that doesn't exist.
 * The operator port serves everything, so its pages can use the same API and assets.
 * Like the public port it binds 127.0.0.1 unless {@code ops.address} says otherwise (the
 * container sets 0.0.0.0, and Compose publishes it on the host's 127.0.0.1 only).
 */
@Configuration
class OperatorPort {

    /**
     * Request paths served only on the operator port. {@code path} must be the container's
     * decoded, normalised path ({@link #pathOf}), never the raw URI: "/api/dead%2dletters",
     * "/api;x/dead-letters" or "/./dead-letters.html" reach the same handlers. Case is ignored,
     * since a case-insensitive file system can serve "/DEAD-LETTERS.html".
     */
    static boolean isOperatorPath(String path) {
        String p = path.toLowerCase(java.util.Locale.ROOT);
        return p.startsWith("/dead-letters") || p.startsWith("/api/dead-letters");
    }

    /** The path the request is routed on: decoded, without path parameters, dot segments resolved. */
    static String pathOf(HttpServletRequest request) {
        String pathInfo = request.getPathInfo();
        return request.getServletPath() + (pathInfo == null ? "" : pathInfo);
    }

    @Bean
    WebServerFactoryCustomizer<TomcatServletWebServerFactory> operatorConnector(
            @Value("${ops.port:8082}") int port, @Value("${ops.address:127.0.0.1}") String address) {
        return factory -> {
            Connector connector = new Connector(TomcatServletWebServerFactory.DEFAULT_PROTOCOL);
            connector.setPort(port);
            connector.setProperty("address", address);
            factory.addAdditionalConnectors(connector);
        };
    }

    /** 404 for an operator path requested on any port but the operator port. */
    @Component
    static final class OperatorPathsFilter extends OncePerRequestFilter {

        private final int operatorPort;

        OperatorPathsFilter(@Value("${ops.port:8082}") int operatorPort) {
            this.operatorPort = operatorPort;
        }

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            String path = pathOf(request);
            if (isOperatorPath(path) && request.getLocalPort() != operatorPort) {
                // The same answer as any unknown path: nothing tells the public these exist.
                response.setStatus(HttpServletResponse.SC_NOT_FOUND);
                response.setContentType("application/json");
                response.setCharacterEncoding(StandardCharsets.UTF_8.name());
                response.getWriter().write("{\"error\":\"No such endpoint: " + jsonEscaped(path) + "\"}");
                return;
            }
            chain.doFilter(request, response);
        }

        private static String jsonEscaped(String s) {
            return s.replace("\\", "\\\\").replace("\"", "\\\"");
        }
    }
}
