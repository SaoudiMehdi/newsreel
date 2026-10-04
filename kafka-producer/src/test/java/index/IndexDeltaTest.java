package index;

import com.imdb.common.model.Actor;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.MockConsumer;
import org.apache.kafka.common.Node;
import org.apache.kafka.common.PartitionInfo;
import org.apache.kafka.common.TopicPartition;
import org.junit.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

public class IndexDeltaTest {

    private static Actor actor(String id, String name, int sitelinks) {
        return Actor.fromIndex(id, "Q" + id.substring(2), name, "1980-01-02", null, sitelinks, null);
    }

    private static Map<String, Long> indexOf(Actor... actors) {
        Map<String, Long> m = new HashMap<>();
        for (Actor a : actors) m.put(a.getId(), IndexDelta.fingerprint(a));
        return m;
    }

    @Test
    public void freshInstallPublishesEverything() {
        IndexDelta.Result r = IndexDelta.compute(Map.of(), List.of(actor("nm1", "A B", 5), actor("nm2", "C D", 6)), 0.05);
        assertEquals(2, r.upserts().size());
        assertTrue(r.removals().isEmpty());
        assertEquals(0, r.unchanged());
    }

    @Test
    public void onlyNewAndChangedActorsArePublished() {
        Map<String, Long> current = indexOf(actor("nm1", "A B", 5), actor("nm2", "C D", 6));
        IndexDelta.Result r = IndexDelta.compute(current, List.of(
                actor("nm1", "A B", 5),      // unchanged
                actor("nm2", "C D", 7),      // sitelinks changed
                actor("nm3", "E F", 5)), 1.0);
        assertEquals(List.of("nm2", "nm3"), r.upserts().stream().map(Actor::getId).toList());
        assertEquals(1, r.unchanged());
    }

    @Test
    public void everyIndexFieldCountsAsAChange() {
        Actor base = Actor.fromIndex("nm1", "Q1", "A B", "1980-01-02", null, 5, null);
        long fp = IndexDelta.fingerprint(base);
        assertNotEquals(fp, IndexDelta.fingerprint(Actor.fromIndex("nm1", "Q1", "A C", "1980-01-02", null, 5, null)));
        assertNotEquals(fp, IndexDelta.fingerprint(Actor.fromIndex("nm1", "Q1", "A B", "1980-01-03", null, 5, null)));
        assertNotEquals(fp, IndexDelta.fingerprint(Actor.fromIndex("nm1", "Q1", "A B", "1980-01-02", "2026-10-01", 5, null)));
        assertNotEquals(fp, IndexDelta.fingerprint(Actor.fromIndex("nm1", "Q2", "A B", "1980-01-02", null, 5, null)));
        assertNotEquals(fp, IndexDelta.fingerprint(Actor.fromIndex("nm1", "Q1", "A B", "1980-01-02", null, 6, null)));
        assertNotEquals(fp, IndexDelta.fingerprint(Actor.fromIndex("nm1", "Q1", "A B", "1980-01-02", null, 5, "99")));
        assertEquals(fp, IndexDelta.fingerprint(Actor.fromJson(base.toJson())));
    }

    @Test
    public void actorsThatLeftTheIndexAreRemoved() {
        Map<String, Long> current = indexOf(actor("nm1", "A B", 5), actor("nm2", "C D", 6), actor("nm3", "E F", 5));
        IndexDelta.Result r = IndexDelta.compute(current, List.of(actor("nm1", "A B", 5), actor("nm3", "E F", 5)), 0.5);
        assertEquals(List.of("nm2"), r.removals());
        assertEquals(0, r.removalsWithheld());
    }

    @Test
    public void tooManyRemovalsAtOnceAreWithheldButChangesStillGoOut() {
        List<Actor> before = new ArrayList<>();
        for (int i = 1; i <= 100; i++) before.add(actor("nm" + i, "Name " + i, 5));
        Map<String, Long> current = indexOf(before.toArray(new Actor[0]));
        // 10 of 100 vanish (10% > 5%), and one new actor appears.
        List<Actor> fresh = new ArrayList<>(before.subList(10, 100));
        fresh.add(actor("nm999", "New One", 5));

        IndexDelta.Result r = IndexDelta.compute(current, fresh, 0.05);

        assertTrue(r.removals().isEmpty());
        assertEquals(10, r.removalsWithheld());
        assertEquals(List.of("nm999"), r.upserts().stream().map(Actor::getId).toList());
    }

    // ------------------------------------------------------------ ActorTopicSnapshot

    private static final String TOPIC = "ActorTopic";
    private static final TopicPartition P0 = new TopicPartition(TOPIC, 0);

    @Test
    public void snapshotKeepsTheLatestVersionAndAppliesTombstones() {
        Actor v1 = actor("nm1", "A B", 5), v2 = actor("nm1", "A B", 9), gone = actor("nm2", "C D", 6);
        List<ConsumerRecord<String, String>> records = List.of(
                new ConsumerRecord<>(TOPIC, 0, 0, "nm1", v1.toJson()),
                new ConsumerRecord<>(TOPIC, 0, 1, "nm2", gone.toJson()),
                new ConsumerRecord<>(TOPIC, 0, 2, "nm1", v2.toJson()),
                new ConsumerRecord<>(TOPIC, 0, 3, "nm2", null),
                new ConsumerRecord<>(TOPIC, 0, 4, "nm3", "{not json"));
        MockConsumer<String, String> consumer = new MockConsumer<>("earliest");
        Node node = new Node(0, "localhost", 9092);
        consumer.updatePartitions(TOPIC, List.of(new PartitionInfo(TOPIC, 0, node, new Node[]{node}, new Node[]{node})));
        consumer.updateBeginningOffsets(Map.of(P0, 0L));
        consumer.updateEndOffsets(Map.of(P0, (long) records.size()));
        consumer.schedulePollTask(() -> records.forEach(consumer::addRecord));

        Map<String, Long> snapshot = ActorTopicSnapshot.read(consumer, TOPIC, Duration.ofSeconds(5));

        assertEquals(Map.of("nm1", IndexDelta.fingerprint(v2)), snapshot);
    }

    @Test
    public void emptyTopicGivesAnEmptySnapshot() {
        MockConsumer<String, String> consumer = new MockConsumer<>("earliest");
        Node node = new Node(0, "localhost", 9092);
        consumer.updatePartitions(TOPIC, List.of(new PartitionInfo(TOPIC, 0, node, new Node[]{node}, new Node[]{node})));
        consumer.updateBeginningOffsets(Map.of(P0, 0L));
        consumer.updateEndOffsets(Map.of(P0, 0L));

        assertTrue(ActorTopicSnapshot.read(consumer, TOPIC, Duration.ofSeconds(5)).isEmpty());
    }
}
