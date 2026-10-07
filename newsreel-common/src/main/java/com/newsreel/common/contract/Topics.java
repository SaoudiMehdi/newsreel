package com.newsreel.common.contract;

import com.newsreel.common.config.AppConfig;

/**
 * Kafka topic names. Overridable per deployable through config.properties, but the
 * default lives in one place so producer and consumers can't drift apart silently.
 */
public final class Topics {

    private Topics() {}

    public static String actor() {
        return AppConfig.get("kafka.topic.actor", "ActorTopic");
    }

    public static String news() {
        return AppConfig.get("kafka.topic.news", "NewsTopic");
    }

    /** Records a consumer can never process, with why (ADR-0044). Shared by every consumer. */
    public static String deadLetter() {
        return AppConfig.get("kafka.topic.deadLetter", "DeadLetterTopic");
    }
}
