package readapi.domain.model;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** ADR-0081: stories about crime, health or private life are shown without a face. */
class SensitiveTopicTest {

    @Test
    void crimeHealthAndPrivateLifeAreSensitive() {
        assertTrue(SensitiveTopic.in("Actor Arrested for DUI in Los Angeles", null));
        assertTrue(SensitiveTopic.in("Star sues former manager", null));
        assertTrue(SensitiveTopic.in("Actress reveals cancer diagnosis", null));
        assertTrue(SensitiveTopic.in("Couple split from each other after 10 years", null));
        assertTrue(SensitiveTopic.in("She is pregnant with her second child", null));
        assertTrue(SensitiveTopic.in("A quiet week", "He was hospitalized on Sunday."), "the summary counts too");
    }

    @Test
    void courtReportsAreSensitive() {
        // ADR-0090: the trial stories the first list missed (November 2026)
        assertTrue(SensitiveTopic.in("Channel 4 documentary 'poisoned the well' against him, court hears", null));
        assertTrue(SensitiveTopic.in("He Is Not ‘Some Kind of Psychopath Who Rapes People,’ Defense Lawyer Says", null));
        assertTrue(SensitiveTopic.in("Brand’s Defense Argues Channel 4 Film “Poisoned Well Of Justice”", null));
        assertTrue(SensitiveTopic.in("The jury heard from a former assistant", null));
        assertTrue(SensitiveTopic.in("She will testify next week", null));
    }

    @Test
    void festivalJuriesAndFilmTitlesAreNot() {
        assertFalse(SensitiveTopic.in("Actress joins the Cannes jury", null));
        assertFalse(SensitiveTopic.in("Venice jury president named", null));
        assertFalse(SensitiveTopic.in("A Few Good Men: the defense of a classic", null));
    }

    @Test
    void ordinaryNewsIsNot() {
        assertFalse(SensitiveTopic.in("Tom Hardy joins MobLand season 3", "The series returns next year."));
        assertFalse(SensitiveTopic.in("Box office: a record weekend", null));
        assertFalse(SensitiveTopic.in("Supercharged sequel sets its date", null), "whole words only");
        assertFalse(SensitiveTopic.in(null, null));
    }
}
