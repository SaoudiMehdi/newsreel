package matcher;

import com.imdb.common.model.Actor;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.MockConsumer;
import org.apache.kafka.common.Node;
import org.apache.kafka.common.PartitionInfo;
import org.apache.kafka.common.TopicPartition;
import org.junit.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class ActorIndexLoaderTest {

    private static final String TOPIC = "ActorTopic";
    private static final TopicPartition P0 = new TopicPartition(TOPIC, 0);

    private static MockConsumer<String, String> consumerWith(List<ConsumerRecord<String, String>> records) {
        MockConsumer<String, String> consumer = new MockConsumer<>("earliest");
        Node node = new Node(0, "localhost", 9092);
        consumer.updatePartitions(TOPIC, List.of(new PartitionInfo(TOPIC, 0, node, new Node[]{node}, new Node[]{node})));
        consumer.updateBeginningOffsets(Map.of(P0, 0L));
        consumer.updateEndOffsets(Map.of(P0, (long) records.size()));
        // Records can only be added once the partition is assigned, i.e. inside the first poll.
        consumer.schedulePollTask(() -> records.forEach(consumer::addRecord));
        return consumer;
    }

    private static ConsumerRecord<String, String> actor(long offset, String id, String name) {
        return new ConsumerRecord<>(TOPIC, 0, offset, id,
                Actor.fromIndex(id, "Q" + offset, name, "1968-09-28", null, 10, null).toJson());
    }

    @Test
    public void becomesReadyAfterReplayingTheTopic() throws Exception {
        NameIndex index = new NameIndex();
        MockConsumer<String, String> consumer = consumerWith(List.of(
                actor(0, "nm1", "Naomi Watts"),
                actor(1, "nm2", "Hilary Duff"),
                new ConsumerRecord<>(TOPIC, 0, 2, "nm3", "{not json")));
        ActorIndexLoader loader = new ActorIndexLoader(consumer, TOPIC, index);
        Thread thread = new Thread(loader);
        thread.start();

        assertTrue("ready once caught up", loader.awaitReady(5, TimeUnit.SECONDS));
        assertEquals(Set.of("nm1"), index.match("Naomi Watts stars"));
        assertEquals(2, index.size()); // the undecodable record is skipped

        loader.stop();
        thread.join(5_000);
        assertFalse(thread.isAlive());
    }

    @Test
    public void withAMinimumItWaitsForTheTopicToFillUp() throws Exception {
        NameIndex index = new NameIndex();
        // The topic holds 2 actors at start; IndexSync adds a third a few polls later.
        MockConsumer<String, String> consumer = consumerWith(List.of(
                actor(0, "nm1", "Naomi Watts"),
                actor(1, "nm2", "Hilary Duff")));
        consumer.schedulePollTask(() -> { });
        consumer.schedulePollTask(() -> {
            consumer.updateEndOffsets(Map.of(P0, 3L));
            consumer.addRecord(actor(2, "nm3", "Ben Whishaw"));
        });
        ActorIndexLoader loader = new ActorIndexLoader(consumer, TOPIC, index, 3);
        Thread thread = new Thread(loader);
        thread.start();

        assertTrue("ready once the third actor arrives", loader.awaitReady(5, TimeUnit.SECONDS));
        assertEquals("never ready with only the first two", 3, index.size());

        loader.stop();
        thread.join(5_000);
    }

    @Test
    public void withAMinimumAnIndexThatStaysSmallIsNeverReady() throws Exception {
        NameIndex index = new NameIndex();
        ActorIndexLoader loader = new ActorIndexLoader(consumerWith(List.of(actor(0, "nm1", "Naomi Watts"))), TOPIC, index, 2);
        Thread thread = new Thread(loader);
        thread.start();

        assertFalse(loader.awaitReady(1, TimeUnit.SECONDS));
        assertEquals(1, index.size());

        loader.stop();
        thread.join(5_000);
        assertFalse(thread.isAlive());
    }

    @Test
    public void tombstoneRemovesTheActor() {
        NameIndex index = new NameIndex();
        ActorIndexLoader loader = new ActorIndexLoader(new MockConsumer<>("earliest"), TOPIC, index);

        loader.apply(actor(0, "nm1", "Naomi Watts"));
        loader.apply(new ConsumerRecord<>(TOPIC, 0, 1, "nm1", null));

        assertTrue(index.match("Naomi Watts stars").isEmpty());
    }
}
