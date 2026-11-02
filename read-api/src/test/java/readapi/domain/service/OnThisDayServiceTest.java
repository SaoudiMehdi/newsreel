package readapi.domain.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import readapi.domain.SampleData;
import readapi.domain.model.Actor;
import readapi.domain.model.DiedOn;
import readapi.domain.port.InMemoryActorReadStore;

import java.time.LocalDate;
import java.time.MonthDay;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** ADR-0052: actors who died on a day, from the in-memory index; today is 2026-10-04 (UTC). */
class OnThisDayServiceTest {

    private final InMemoryActorReadStore store = new InMemoryActorReadStore();
    private final ActorSearchService index = new ActorSearchService(store, SampleData.TODAY);
    private final OnThisDayService service = new OnThisDayService(index, SampleData.TODAY);

    private void actor(String id, String name, LocalDate born, LocalDate died, Integer sitelinks) {
        store.actors.put(id, new Actor(id, name, born, died, sitelinks, null, null));
    }

    @BeforeEach
    void data() {
        actor("Q1", "Died Today Famous", LocalDate.of(1930, 5, 1), LocalDate.of(1996, 10, 4), 120);
        actor("Q2", "Died Today Less Known", LocalDate.of(1950, 1, 1), LocalDate.of(2016, 10, 4), 40);
        actor("Q3", "No Birth Date", null, LocalDate.of(2001, 10, 4), null);
        actor("Q4", "Died Another Day", LocalDate.of(1920, 3, 3), LocalDate.of(1980, 10, 5), 200);
        actor("Q5", "Still Alive", LocalDate.of(1960, 10, 4), null, 300);
        actor("Q6", "Leap Day", LocalDate.of(1910, 6, 6), LocalDate.of(1964, 2, 29), 10);
        index.refresh();
    }

    private List<String> ids(DiedOn d) {
        return d.actors().stream().map(e -> e.actor().id()).toList();
    }

    @Test
    void todayInUtcMostNotableFirstAndUnrankedLast() {
        DiedOn d = service.diedOn(null, 50);
        assertEquals(MonthDay.of(10, 4), d.day());
        assertEquals(LocalDate.of(2026, 10, 4), d.asOf());
        assertEquals(List.of("Q1", "Q2", "Q3"), ids(d), "the living, and those who died another day, are left out");
    }

    @Test
    void ageAtDeathAndYearsAgo() {
        DiedOn.Entry famous = service.diedOn(null, 50).actors().get(0);
        assertEquals(66, famous.ageAtDeath());
        assertEquals(30, famous.yearsAgo());
        DiedOn.Entry noBirth = service.diedOn(null, 50).actors().get(2);
        assertNull(noBirth.ageAtDeath(), "no birth date, no age");
        assertEquals(25, noBirth.yearsAgo());
    }

    @Test
    void aYearMostNotableFirstAndThisYearByDefault() {
        actor("Q7", "Died This Year", LocalDate.of(1940, 1, 1), LocalDate.of(2026, 3, 1), 30);
        actor("Q8", "Died This Year Too", LocalDate.of(1950, 1, 1), LocalDate.of(2026, 9, 9), 90);
        index.refresh();
        assertEquals(List.of("Q8", "Q7"), service.diedIn(null, 50).actors().stream().map(e -> e.actor().id()).toList());
        assertEquals(2026, service.diedIn(null, 50).year());
        assertEquals(List.of("Q2"), service.diedIn(2016, 50).actors().stream().map(e -> e.actor().id()).toList());
        assertEquals(2, service.diedIn(2026, 1).diedThatYear(), "the count is before the limit");
        assertTrue(service.diedIn(1800, 50).actors().isEmpty());
    }

    @Test
    void anotherDayAndTheLimit() {
        assertEquals(List.of("Q4"), ids(service.diedOn(MonthDay.of(10, 5), 50)));
        DiedOn limited = service.diedOn(null, 1);
        assertEquals(List.of("Q1"), ids(limited));
        assertEquals(3, limited.diedThatDay(), "the count is before the limit");
    }

    @Test
    void the29thOfFebruaryAndEmptyDays() {
        assertEquals(List.of("Q6"), ids(service.diedOn(MonthDay.of(2, 29), 50)));
        DiedOn none = service.diedOn(MonthDay.of(1, 1), 50);
        assertTrue(none.actors().isEmpty());
        assertEquals(0, none.diedThatDay());
    }

    @Test
    void followsTheIndexRefresh() {
        store.actors.remove("Q1");
        assertEquals(3, service.diedOn(null, 50).diedThatDay(), "the previous index serves until the next refresh");
        index.refresh();
        assertEquals(List.of("Q2", "Q3"), ids(service.diedOn(null, 50)));
    }

    @Test
    void nobodyBeforeTheFirstRefresh() {
        OnThisDayService fresh = new OnThisDayService(new ActorSearchService(store, SampleData.TODAY), SampleData.TODAY);
        assertEquals(0, fresh.diedOn(null, 50).diedThatDay());
    }
}
