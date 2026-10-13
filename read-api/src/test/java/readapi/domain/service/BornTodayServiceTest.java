package readapi.domain.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import readapi.domain.SampleData;
import readapi.domain.model.Actor;
import readapi.domain.model.BornToday;
import readapi.domain.model.NewsLink;
import readapi.domain.port.InMemoryActorReadStore;

import java.time.LocalDate;
import java.time.MonthDay;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The born-today rules, in plain Java: no Spring, no Cassandra. */
class BornTodayServiceTest {

    private final InMemoryActorReadStore store = new InMemoryActorReadStore();
    private final BornTodayService service = new BornTodayService(store, SampleData.TODAY);

    @BeforeEach
    void data() {
        SampleData.load(store);
    }

    @Test
    void defaultsToTodayInUtcAndComputesAgeAtDeath() {
        BornToday b = service.bornOn(null, false, 50, 3);
        assertEquals(SampleData.OCT_4, b.day());
        assertEquals(LocalDate.of(2026, 10, 4), b.asOf());
        assertEquals(49, b.actors().get(0).age(), "age at death, not today");
    }

    @Test
    void listsSubjectsFirstThenNewest() {
        List<NewsLink> news = service.bornOn(SampleData.NOV_12, false, 50, 3).actors().get(0).news();
        assertEquals(List.of("Title 3", "Title 1", "Title 4"), news.stream().map(NewsLink::title).toList());
    }

    @Test
    void keepsActorsWithoutNewsUnlessOnlyInNewsIsAsked() {
        assertEquals(2, service.bornOn(SampleData.NOV_12, false, 50, 3).actors().size());
        BornToday inNews = service.bornOn(SampleData.NOV_12, true, 50, 3);
        assertEquals(1, inNews.actors().size());
        assertEquals(2, inNews.bornThatDay(), "the count before filtering");
        assertEquals(SampleData.HATHAWAY, inNews.actors().get(0).actor().id());
    }

    @Test
    void limitCapsBothTheActorsAndTheReads() {
        BornToday b = service.bornOn(SampleData.NOV_12, false, 1, 1);
        assertEquals(1, b.actors().size());
        assertTrue(store.calls.contains("latestNews 1 x 4"), store.calls.toString());
    }

    @Test
    void zeroNewsPerActorReadsNoNews() {
        service.bornOn(SampleData.NOV_12, false, 50, 0);
        assertTrue(store.calls.stream().noneMatch(c -> c.startsWith("latestNews")), store.calls.toString());
    }

    @Test
    void ageIsOnTheBirthdayAndNullWithoutABirthDate() {
        Actor a = new Actor("Q1", "A", LocalDate.of(1982, 11, 12), null, 1, null, null);
        assertEquals(44, a.ageOn(LocalDate.of(2026, 11, 12)), "on the birthday");
        assertEquals(43, a.ageOn(LocalDate.of(2026, 11, 11)), "the day before");
        assertNull(new Actor("Q2", "B", null, null, 1, null, null).ageOn(LocalDate.of(2026, 1, 1)));
        assertNull(new Actor("Q3", "C", LocalDate.of(2030, 1, 1), null, 1, null, null).ageOn(LocalDate.of(2026, 1, 1)));
    }

    @Test
    void anUnknownDayIsEmpty() {
        BornToday b = service.bornOn(MonthDay.of(2, 29), true, 50, 3);
        assertEquals(0, b.bornThatDay());
        assertTrue(b.actors().isEmpty());
    }

    @Test
    void daysAreConsecutiveFromTodayWithoutNews() {
        List<BornToday> week = service.days(null, 3, 5);

        assertEquals(List.of(MonthDay.of(10, 4), MonthDay.of(10, 5), MonthDay.of(10, 6)),
                week.stream().map(BornToday::day).toList());
        assertEquals(1, week.get(0).actors().size());
        assertTrue(week.get(0).actors().get(0).news().isEmpty());
        // One birthday read per day, in parallel (any order), and no news read at all. The
        // answer keeps the days' order whatever order the reads finish in.
        assertEquals(java.util.Set.of("bornOn --10-04", "bornOn --10-05", "bornOn --10-06"),
                java.util.Set.copyOf(store.calls));
        assertEquals(3, store.calls.size());
    }

    @Test
    void daysStartWhereAskedAndCapEachDay() {
        List<BornToday> days = service.days(MonthDay.of(11, 11), 2, 1);

        assertEquals(MonthDay.of(11, 12), days.get(1).day());
        assertEquals(2, days.get(1).bornThatDay());
        assertEquals(1, days.get(1).actors().size());
    }
}
