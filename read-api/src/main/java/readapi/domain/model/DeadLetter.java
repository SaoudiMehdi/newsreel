package readapi.domain.model;

import java.time.Instant;

/**
 * A record a consumer could never process, as kept in DeadLetterTopic (ADR-0044): where it
 * came from, the original record verbatim, and why it failed.
 */
public record DeadLetter(String originalTopic, int originalPartition, long originalOffset, String originalKey,
                         String originalValue, String exceptionClass, String exceptionMessage, String stackTrace,
                         String consumerApp, Instant failedAt) {}
