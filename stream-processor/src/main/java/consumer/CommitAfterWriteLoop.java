package consumer;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.Tags;
import org.apache.kafka.clients.consumer.CommitFailedException;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.RebalanceInProgressException;
import org.apache.kafka.common.errors.WakeupException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;

/**
 * The poll → handle → commit loop shared by ActorConsumer and NewsMatcher (ADR-0026).
 *
 * An offset is committed only once its record is handled, and a record is never
 * committed past while it can still succeed. Failures split two ways:
 *
 * - Transient (isTransient: e.g. Cassandra unreachable): the partition is rewound to the
 *   failed record and paused, with exponential backoff. Later records in that partition
 *   wait, so nothing commits past the failure, and the record is retried until it
 *   succeeds. Other partitions keep flowing.
 * - Anything else (e.g. malformed JSON): retrying can never succeed, so the record is sent
 *   to the dead letters ({@link DeadLetters}, DeadLetterTopic, ADR-0044) and only then
 *   committed past, instead of wedging the partition. If storing the dead letter fails, the
 *   record is treated as transient: rewound, paused and retried, never dropped.
 *
 * Before this class, a failed record was simply not committed, and the next successful
 * record in the same partition committed past it, so transient failures were lost too.
 */
public final class CommitAfterWriteLoop {

    @FunctionalInterface
    public interface RecordHandler {
        void handle(ConsumerRecord<String, String> record) throws Exception;
    }

    private static final Logger log = LoggerFactory.getLogger(CommitAfterWriteLoop.class);

    private final String name;
    private final Consumer<String, String> consumer;
    private final RecordHandler handler;
    private final Predicate<Exception> isTransient;
    private final DeadLetters deadLetters;
    private final Duration pollTimeout;
    private final Duration initialBackoff;
    private final Duration maxBackoff;

    private final Set<TopicPartition> paused = new HashSet<>();
    private Duration nextBackoff;
    private long resumeAtNanos;
    private volatile boolean running = true;

    // Metrics (ADR-0045), tagged by consumer. Created up front, at 0, so the first event is an
    // increase Prometheus can see (a series first scraped at 1 shows no increase). The gauge's
    // value is one per consumer name per JVM, held here: a gauge keeps the first object
    // registered under its name and tags, only weakly, so a per-instance value would be
    // ignored by a later loop of the same name (and could be garbage collected).
    private static final Map<String, AtomicLong> LAST_PROCESSED = new ConcurrentHashMap<>();
    private final Counter processed;
    private final Counter transientFailures;
    private final Counter deadLettered;
    private final AtomicLong lastProcessedEpochSeconds;

    public CommitAfterWriteLoop(String name, Consumer<String, String> consumer, RecordHandler handler,
                                Predicate<Exception> isTransient, DeadLetters deadLetters, Duration pollTimeout,
                                Duration initialBackoff, Duration maxBackoff) {
        this.name = name;
        this.consumer = consumer;
        this.handler = handler;
        this.isTransient = isTransient;
        this.deadLetters = deadLetters;
        this.pollTimeout = pollTimeout;
        this.initialBackoff = initialBackoff;
        this.maxBackoff = maxBackoff;
        this.nextBackoff = initialBackoff;
        this.processed = Metrics.counter("pipeline.records.processed", "consumer", name);
        this.transientFailures = Metrics.counter("pipeline.records.transient.failures", "consumer", name);
        this.deadLettered = Metrics.counter("pipeline.records.dead.lettered", "consumer", name);
        this.lastProcessedEpochSeconds = LAST_PROCESSED.computeIfAbsent(name, n -> Metrics.gauge(
                "pipeline.records.last.processed.seconds", Tags.of("consumer", n), new AtomicLong(), AtomicLong::get));
    }

    /** Polls until {@link #stop()} is called. */
    public void run() {
        try {
            while (running) {
                pollOnce();
            }
        } catch (WakeupException e) {
            if (running) throw e; // woken up without being asked to stop
        }
    }

    /** Safe to call from another thread, e.g. a JVM shutdown hook. */
    public void stop() {
        running = false;
        consumer.wakeup();
    }

    void pollOnce() {
        resumeIfDue();
        ConsumerRecords<String, String> records = consumer.poll(pollTimeout);
        for (TopicPartition partition : records.partitions()) {
            for (ConsumerRecord<String, String> record : records.records(partition)) {
                if (!process(partition, record)) {
                    break; // partition rewound and paused: the rest of its batch is re-fetched later
                }
            }
        }
    }

    /** @return false if the partition was rewound and paused, true to continue with it */
    private boolean process(TopicPartition partition, ConsumerRecord<String, String> record) {
        try {
            handler.handle(record);
            nextBackoff = initialBackoff;
            processed.increment();
            lastProcessedEpochSeconds.set(System.currentTimeMillis() / 1000);
        } catch (WakeupException e) {
            throw e;
        } catch (Exception e) {
            if (isTransient.test(e)) {
                transientFailures.increment();
                rewindAndPause(partition, record.offset(), e);
                return false;
            }
            try {
                deadLetters.send(name, record, e);
            } catch (Exception deadLetterFailure) {
                // Not stored anywhere yet: don't commit past it. Retry like a transient failure.
                log.error("{}: couldn't store record {}@{} as a dead letter ({}); retrying it",
                        name, partition, record.offset(), deadLetterFailure.toString());
                transientFailures.increment();
                rewindAndPause(partition, record.offset(), deadLetterFailure);
                return false;
            }
            deadLettered.increment();
            log.error("{}: record {}@{} can't be processed ({}: {}); sent to the dead letters and skipped",
                    name, partition, record.offset(), e.getClass().getSimpleName(), e.getMessage());
        }
        commit(partition, record.offset() + 1);
        return true;
    }

    private void rewindAndPause(TopicPartition partition, long offset, Exception cause) {
        consumer.seek(partition, offset);
        consumer.pause(Set.of(partition));
        paused.add(partition);
        resumeAtNanos = System.nanoTime() + nextBackoff.toNanos();
        log.warn("{}: transient failure at {}@{} ({}: {}); retrying in {} ms",
                name, partition, offset, cause.getClass().getSimpleName(), cause.getMessage(), nextBackoff.toMillis());
        Duration doubled = nextBackoff.multipliedBy(2);
        nextBackoff = doubled.compareTo(maxBackoff) > 0 ? maxBackoff : doubled;
    }

    private void resumeIfDue() {
        if (paused.isEmpty() || System.nanoTime() < resumeAtNanos) {
            return;
        }
        // A rebalance may have revoked some of them; resume() rejects unassigned partitions.
        Set<TopicPartition> stillAssigned = new HashSet<>(paused);
        stillAssigned.retainAll(consumer.assignment());
        consumer.resume(stillAssigned);
        paused.clear();
    }

    private void commit(TopicPartition partition, long nextOffset) {
        try {
            consumer.commitSync(Map.of(partition, new OffsetAndMetadata(nextOffset)));
        } catch (CommitFailedException | RebalanceInProgressException e) {
            // The partition moved to another instance; it resumes from the last committed
            // offset and replays this record, which the idempotent upsert absorbs (ADR-0009).
            log.warn("{}: commit of {}@{} failed during a rebalance; the partition's new owner will replay it",
                    name, partition, nextOffset - 1);
        }
    }
}
