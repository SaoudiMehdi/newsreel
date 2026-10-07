package com.newsreel.common.metrics;

import com.newsreel.common.config.AppConfig;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.binder.jvm.JvmGcMetrics;
import io.micrometer.core.instrument.binder.jvm.JvmMemoryMetrics;
import io.micrometer.core.instrument.binder.jvm.JvmThreadMetrics;
import io.micrometer.core.instrument.binder.system.ProcessorMetrics;
import io.micrometer.core.instrument.binder.system.UptimeMetrics;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

/**
 * Exposes a service's metrics for Prometheus (ADR-0045). The pipeline's classes record into
 * Micrometer's global registry ({@code Metrics.counter(...)}); this adds a Prometheus
 * registry to it, binds the JVM metrics, and serves {@code GET /metrics} on
 * {@code metrics.port} (default 9404), on the container's network only.
 *
 * Calling it is optional: without it, meters are recorded into an empty global registry and
 * cost nothing. Tests add their own registry to the global one instead.
 */
public final class MetricsServer {

    private static HttpServer server;
    private static PrometheusMeterRegistry registry;

    private MetricsServer() {}

    /**
     * Starts the endpoint, once per JVM; later calls return the same registry.
     *
     * @param app the service's name, added to every metric as the {@code app} tag
     * @return the registry, e.g. to bind client metrics to
     */
    public static PrometheusMeterRegistry start(String app) {
        return start(app, AppConfig.getInt("metrics.port", 9404));
    }

    /** As {@link #start(String)}, on an explicit port (tests, which have no config.properties). */
    public static synchronized PrometheusMeterRegistry start(String app, int port) {
        if (registry != null) return registry;
        registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        registry.config().commonTags("app", app);
        new JvmMemoryMetrics().bindTo(registry);
        new JvmGcMetrics().bindTo(registry);
        new JvmThreadMetrics().bindTo(registry);
        new ProcessorMetrics().bindTo(registry);
        new UptimeMetrics().bindTo(registry);
        Metrics.addRegistry(registry);

        try {
            server = HttpServer.create(new InetSocketAddress(port), 0);
        } catch (IOException e) {
            throw new IllegalStateException("Can't serve metrics on port " + port, e);
        }
        PrometheusMeterRegistry scraped = registry;
        server.createContext("/metrics", exchange -> {
            byte[] body = scraped.scrape().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/plain; version=0.0.4; charset=utf-8");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        return registry;
    }
}
