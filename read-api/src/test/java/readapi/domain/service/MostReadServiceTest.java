package readapi.domain.service;

import org.junit.jupiter.api.Test;
import readapi.domain.SampleData;
import readapi.domain.model.MostRead;
import readapi.domain.port.InMemoryPageviewSource;
import readapi.domain.port.PageviewSource.TopArticle;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** ADR-0080: the actors most read about on Wikipedia yesterday, next to the news. */
class MostReadServiceTest {

    private final InMemoryPageviewSource source = new InMemoryPageviewSource();
    private final Set<String> listed = new java.util.HashSet<>(Set.of("Q1", "Q2", "Q3"));
    private final MostReadService service = new MostReadService(source, SampleData.TODAY, listed::contains);
    // SampleData.TODAY is 2026-10-04
    private final LocalDate yesterday = LocalDate.parse("2026-10-03");

    @Test
    void onlyListedActorsInTheOrderReadOnce() {
        source.top.put(yesterday, List.of(new TopArticle("Main_Page", 9_000_000), new TopArticle("Big_Event", 800_000),
                new TopArticle("Anne_Example", 300_000), new TopArticle("Anne_E.", 200_000),
                new TopArticle("Tom_Sample", 100_000), new TopArticle("Politician", 90_000)));
        source.ids.putAll(Map.of("Anne_Example", "Q1", "Anne_E.", "Q1", "Tom_Sample", "Q2",
                "Politician", "Q99", "Big_Event", "Q50"));

        service.refresh();
        MostRead read = service.mostRead(10);

        assertEquals(yesterday, read.day());
        assertEquals(List.of(new MostRead.Entry("Q1", 300_000), new MostRead.Entry("Q2", 100_000)), read.actors());
        assertEquals(List.of(new MostRead.Entry("Q1", 300_000)), service.mostRead(1).actors());
    }

    @Test
    void nothingBeforeTheFirstRefreshAndARequestNeverCallsWikimedia() {
        source.top.put(yesterday, List.of(new TopArticle("Anne_Example", 50)));
        source.ids.put("Anne_Example", "Q1");

        assertTrue(service.mostRead(10).actors().isEmpty());
        assertTrue(source.calls.isEmpty(), "only the scheduled refresh calls Wikimedia");
    }

    @Test
    void theDayBeforeWhenYesterdayIsNotOutYet() {
        LocalDate dayBefore = yesterday.minusDays(1);
        source.top.put(dayBefore, List.of(new TopArticle("Anne_Example", 50)));
        source.ids.put("Anne_Example", "Q1");

        service.refresh();

        assertEquals(dayBefore, service.mostRead(10).day());
        assertEquals(1, service.mostRead(10).actors().size());
    }

    @Test
    void whoIsListedIsDecidedWhenRead() {
        // Built before the index knew Q3: listed later, shown then; excluded later, hidden at once
        source.top.put(yesterday, List.of(new TopArticle("Anne_Example", 50), new TopArticle("New_Star", 45)));
        source.ids.putAll(Map.of("Anne_Example", "Q1", "New_Star", "Q4"));
        service.refresh();
        assertEquals(List.of("Q1"), ids(service.mostRead(10)));

        listed.add("Q4");
        listed.remove("Q1");

        assertEquals(List.of("Q4"), ids(service.mostRead(10)));
    }

    @Test
    void aFailedRefreshKeepsTheLastList() {
        source.top.put(yesterday, List.of(new TopArticle("Anne_Example", 50)));
        source.ids.put("Anne_Example", "Q1");
        service.refresh();

        source.top.clear();   // Wikimedia unreachable

        assertEquals(0, service.refresh());
        assertEquals(List.of("Q1"), ids(service.mostRead(10)));
    }

    private static List<String> ids(MostRead read) {
        return read.actors().stream().map(MostRead.Entry::actorId).toList();
    }
}
