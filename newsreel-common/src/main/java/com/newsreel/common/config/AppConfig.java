package com.newsreel.common.config;

import java.io.IOException;
import java.io.InputStream;
import java.util.Properties;

/**
 * Loads config.properties from the classpath of whichever deployable is running.
 * This module ships no config.properties of its own — each module keeps its own.
 *
 * Any key can be overridden by an environment variable named after it
 * ({@code kafka.broker} → {@code KAFKA_BROKER}), which is how containers point at
 * {@code kafka} / {@code cassandra} instead of {@code localhost}. See {@link EnvOverride}.
 */
public final class AppConfig {

    private static final Properties props = new Properties();

    static {
        try (InputStream in = AppConfig.class.getClassLoader().getResourceAsStream("config.properties")) {
            if (in == null) throw new ExceptionInInitializerError("config.properties not found on classpath");
            props.load(in);
        } catch (IOException e) {
            throw new ExceptionInInitializerError("Failed to load config.properties: " + e.getMessage());
        }
    }

    private AppConfig() {}

    public static String get(String key) {
        return EnvOverride.lookup(key, System::getenv, props);
    }

    public static String get(String key, String defaultValue) {
        String val = get(key);
        return val != null ? val : defaultValue;
    }

    public static int getInt(String key, int defaultValue) {
        String val = get(key);
        if (val == null) return defaultValue;
        try {
            return Integer.parseInt(val.trim());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }
}
