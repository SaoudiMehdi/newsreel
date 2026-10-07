package com.newsreel.common.config;

import java.util.Locale;
import java.util.Properties;
import java.util.function.Function;

/**
 * Resolution order for a config key: environment variable, then config.properties, then
 * the caller's default. The environment variable name is the key upper-cased with dots
 * replaced by underscores: {@code kafka.broker} → {@code KAFKA_BROKER}. A blank variable
 * counts as unset, so Compose's {@code ${VAR:-}} pattern doesn't override anything.
 *
 * Kept separate from AppConfig so it can be tested without a config.properties on the
 * classpath (ADR-0013, ADR-0021).
 */
final class EnvOverride {

    private EnvOverride() {}

    static String envName(String key) {
        return key.replace('.', '_').toUpperCase(Locale.ROOT);
    }

    static String lookup(String key, Function<String, String> env, Properties props) {
        String fromEnv = env.apply(envName(key));
        if (fromEnv != null && !fromEnv.isBlank()) {
            return fromEnv;
        }
        return props.getProperty(key);
    }
}
