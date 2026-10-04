package consumer;

import org.apache.kafka.clients.consumer.ConsumerRecord;

/**
 * Where {@link CommitAfterWriteLoop} sends a record that can never be processed, before
 * committing past it (ADR-0044, implementing ADR-0020). If {@link #send} throws, the loop
 * doesn't commit past the record: it pauses the partition and retries, like any transient
 * failure, so a record is never dropped silently.
 */
@FunctionalInterface
public interface DeadLetters {

    /**
     * @param consumerApp the consumer that gave up on the record, e.g. "NewsMatcher"
     * @param cause       why it can't be processed
     * @throws Exception if the record couldn't be stored; the loop retries it later
     */
    void send(String consumerApp, ConsumerRecord<String, String> record, Exception cause) throws Exception;
}
