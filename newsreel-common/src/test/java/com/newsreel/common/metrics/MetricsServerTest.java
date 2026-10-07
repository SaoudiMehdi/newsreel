package com.newsreel.common.metrics;

import io.micrometer.core.instrument.Metrics;
import org.junit.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

public class MetricsServerTest {

    @Test
    public void servesPrometheusTextWithTheAppTagAndJvmMetrics() throws Exception {
        var registry = MetricsServer.start("unit-test", 9404);
        assertSame("idempotent: one registry per JVM", registry, MetricsServer.start("other", 9405));

        Metrics.counter("pipeline.test.events", "kind", "demo").increment(3);
        HttpResponse<String> r = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:9404/metrics")).build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(200, r.statusCode());
        assertTrue(r.headers().firstValue("Content-Type").orElse("").startsWith("text/plain"));
        String body = r.body();
        assertTrue(body, body.contains("pipeline_test_events_total{app=\"unit-test\",kind=\"demo\"} 3.0"));
        assertTrue("JVM metrics are bound", body.contains("jvm_memory_used_bytes"));
    }
}
