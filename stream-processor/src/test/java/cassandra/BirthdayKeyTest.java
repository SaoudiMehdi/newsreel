package cassandra;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

public class BirthdayKeyTest {

    @Test
    public void monthDayIsZeroPadded() {
        assertEquals(new BirthdayKey("09-28", 97, "nm0915208"), BirthdayKey.of("nm0915208", "1968-09-28", 97));
        assertEquals("01-05", BirthdayKey.of("nm1", "2001-01-05", 5).monthDay());
    }

    @Test
    public void notIndexableWithoutSitelinksOrAValidDate() {
        assertNull("records without sitelinks aren't indexed", BirthdayKey.of("nm1", "1968-09-28", null));
        assertNull(BirthdayKey.of("nm1", "1968", 10));
        assertNull(BirthdayKey.of("nm1", "1968-02-30", 10));
        assertNull(BirthdayKey.of("nm1", null, 10));
    }

    @Test
    public void staleWhenSitelinksChange() {
        BirthdayKey before = BirthdayKey.of("nm1", "1968-09-28", 90);
        BirthdayKey after = BirthdayKey.of("nm1", "1968-09-28", 97);

        assertEquals(before, BirthdayKey.stale(before, after));
    }

    @Test
    public void staleWhenBirthDateIsCorrected() {
        BirthdayKey before = BirthdayKey.of("nm1", "1968-09-28", 97);
        BirthdayKey after = BirthdayKey.of("nm1", "1968-09-29", 97);

        assertEquals(before, BirthdayKey.stale(before, after));
    }

    @Test
    public void nothingStaleWhenUnchangedOrNew() {
        BirthdayKey key = BirthdayKey.of("nm1", "1968-09-28", 97);

        assertNull(BirthdayKey.stale(key, BirthdayKey.of("nm1", "1968-09-28", 97)));
        assertNull("first time this actor is seen", BirthdayKey.stale(null, key));
    }

    @Test
    public void nonIndexableRecordNeverRemovesAnEntry() {
        BirthdayKey existing = BirthdayKey.of("nm1", "1968-09-28", 97);

        assertNull(BirthdayKey.stale(existing, null));
    }
}
