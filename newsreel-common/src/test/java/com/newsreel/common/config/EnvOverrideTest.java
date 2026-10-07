package com.newsreel.common.config;

import org.junit.Test;

import java.util.Map;
import java.util.Properties;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

public class EnvOverrideTest {

    private static Properties props(String key, String value) {
        Properties p = new Properties();
        p.setProperty(key, value);
        return p;
    }

    @Test
    public void envNameUpperCasesAndReplacesDots() {
        assertEquals("KAFKA_BROKER", EnvOverride.envName("kafka.broker"));
        assertEquals("KAFKA_CONSUMER_GROUP_ACTOR", EnvOverride.envName("kafka.consumer.group.actor"));
        assertEquals("CSV_ACTORMOVIES", EnvOverride.envName("csv.actorMovies"));
    }

    @Test
    public void environmentWinsOverProperties() {
        String value = EnvOverride.lookup("kafka.broker",
                Map.of("KAFKA_BROKER", "kafka:19092")::get, props("kafka.broker", "localhost:9092"));
        assertEquals("kafka:19092", value);
    }

    @Test
    public void propertiesUsedWhenVariableUnset() {
        String value = EnvOverride.lookup("kafka.broker", Map.<String, String>of()::get,
                props("kafka.broker", "localhost:9092"));
        assertEquals("localhost:9092", value);
    }

    @Test
    public void blankVariableCountsAsUnset() {
        String value = EnvOverride.lookup("cassandra.host", Map.of("CASSANDRA_HOST", "  ")::get,
                props("cassandra.host", "localhost"));
        assertEquals("localhost", value);
    }

    @Test
    public void missingEverywhereReturnsNull() {
        assertNull(EnvOverride.lookup("nope", Map.<String, String>of()::get, new Properties()));
    }
}
