package readapi.domain.service;

import org.junit.jupiter.api.Test;
import readapi.domain.SampleData;
import readapi.domain.model.MostRead;
import readapi.domain.port.InMemoryPageviewSource;
import readapi.domain.port.PageviewSource.TopArticle;

import java.time.LocalDate;
import java.util.List;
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
        source.ids.putAll(java.util.Map.of("Anne_Example", "Q1", "Anne_E.", "Q1", "Tom_Sample", "Q2",
                "Politician", "Q99", "Big_Event", "Q50"));

        MostRead read = service.mostRead(10);

        assertEquals(yesterday, read.day());
        assertEquals(List.of(new MostRead.Entry("Q1", 300_000), new MostRead.Entry("Q2", 100_000)), read.actors());
        assertEquals(List.of(new MostRead.Entry("Q1", 300_000)), service.mostRead(1).actors());
        assertTrue(source.calls.stream().noneMatch(c -> c.contains("Main_Page")));
    }

    @Test
    void theDayBeforeWhenYesterdayIsNotOutYet() {
        LocalDate dayBefore = yesterday.minusDays(1);
        source.top.put(dayBefore, List.of(new TopArticle("Anne_Example", 50)));
        source.ids.put("Anne_Example", "Q1");

        MostRead read = service.mostRead(10);

        assertEquals(dayBefore, read.day());
        assertEquals(1, read.actors().size());
    }

    @Test
    void aRemovalAppliesAtOnceAndAnOutageShowsNothing() {
        source.top.put(yesterday, List.of(new TopArticle("Anne_Example", 50), new TopArticle("Tom_Sample", 40)));
        source.ids.putAll(java.util.Map.of("Anne_Example", "Q1", "Tom_Sample", "Q2"));
        assertEquals(2, service.mostRead(10).actors().size());

        listed.remove("Q1");   // excluded after the list was built: hidden on the next answer
        assertEquals(List.of("Q2"), service.mostRead(10).actors().stream().map(MostRead.Entry::actorId).toList());

        MostReadService empty = new MostReadService(new InMemoryPageviewSource(), SampleData.TODAY, id -> true);
        assertTrue(empty.mostRead(10).actors().isEmpty());
    }
}
