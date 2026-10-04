import org.junit.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class IndexSchedulerTest {

    private static final LocalTime FOUR_AM = LocalTime.of(4, 0);

    private static ZonedDateTime utc(String iso) {
        return ZonedDateTime.parse(iso);
    }

    @Test
    public void nextRunIsLaterTodayWhenTheTimeHasNotPassed() {
        assertEquals(Duration.ofHours(3), IndexScheduler.untilNext(utc("2026-10-04T01:00:00Z"), FOUR_AM));
    }

    @Test
    public void nextRunIsTomorrowWhenTheTimeHasPassedOrIsNow() {
        assertEquals(Duration.ofHours(23), IndexScheduler.untilNext(utc("2026-10-04T05:00:00Z"), FOUR_AM));
        assertEquals(Duration.ofHours(24), IndexScheduler.untilNext(utc("2026-10-04T04:00:00Z"), FOUR_AM));
    }

    @Test
    public void scheduleIsInUtcWhateverTheLocalZone() {
        // 06:00 in Paris (UTC+2 in October) is 04:00 UTC: the run is due now, so next is in 24 h.
        ZonedDateTime paris = ZonedDateTime.of(2026, 10, 4, 6, 0, 0, 0, ZoneId.of("Europe/Paris"));
        assertEquals(Duration.ofHours(24), IndexScheduler.untilNext(paris, FOUR_AM));
    }

    /** Records every wait instead of sleeping; stops after a given number of waits. */
    private static final class RecordingWaiter implements IndexScheduler.Waiter {
        final List<Duration> waits = new ArrayList<>();
        final int stopAfter;

        RecordingWaiter(int stopAfter) {
            this.stopAfter = stopAfter;
        }

        @Override
        public boolean await(Duration d) {
            waits.add(d);
            return waits.size() >= stopAfter;
        }
    }

    private static IndexScheduler scheduler(java.util.concurrent.Callable<Integer> task, RecordingWaiter waiter) {
        Clock clock = Clock.fixed(Instant.parse("2026-10-04T01:00:00Z"), ZoneOffset.UTC);
        return new IndexScheduler(task, clock, waiter, FOUR_AM, Duration.ofMinutes(60), 3);
    }

    @Test
    public void waitsUntilTheScheduledTimeThenRunsDaily() {
        AtomicInteger runs = new AtomicInteger();
        RecordingWaiter waiter = new RecordingWaiter(3);
        scheduler(() -> { runs.incrementAndGet(); return 80_052; }, waiter).run();

        // wait 3 h -> run, wait again (fixed clock: 3 h) -> run, third wait stops it
        assertEquals(2, runs.get());
        assertEquals(List.of(Duration.ofHours(3), Duration.ofHours(3), Duration.ofHours(3)), waiter.waits);
    }

    @Test
    public void aFailedRunIsRetriedThenSucceeds() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        RecordingWaiter waiter = new RecordingWaiter(Integer.MAX_VALUE);
        boolean keepGoing = scheduler(() -> {
            if (calls.incrementAndGet() < 3) throw new java.io.IOException("QLever unreachable");
            return 80_052;
        }, waiter).runWithRetries();

        assertTrue(keepGoing);
        assertEquals(3, calls.get());
        assertEquals(List.of(Duration.ofMinutes(60), Duration.ofMinutes(60)), waiter.waits);
    }

    @Test
    public void afterTheLastRetryItGivesUpUntilTomorrow() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        RecordingWaiter waiter = new RecordingWaiter(Integer.MAX_VALUE);
        boolean keepGoing = scheduler(() -> {
            calls.incrementAndGet();
            throw new java.io.IOException("QLever unreachable");
        }, waiter).runWithRetries();

        assertTrue("the scheduler keeps running for the next day", keepGoing);
        assertEquals("first try + 3 retries", 4, calls.get());
        assertEquals(3, waiter.waits.size());
    }

    @Test
    public void stoppingDuringARetryWaitEndsIt() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        RecordingWaiter waiter = new RecordingWaiter(1);
        boolean keepGoing = scheduler(() -> {
            calls.incrementAndGet();
            throw new java.io.IOException("down");
        }, waiter).runWithRetries();

        assertFalse(keepGoing);
        assertEquals(1, calls.get());
    }
}
