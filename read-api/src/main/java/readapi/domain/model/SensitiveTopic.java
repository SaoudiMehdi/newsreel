package readapi.domain.model;

import java.util.regex.Pattern;

/**
 * Whether a story touches crime, health, or sex and private life (ADR-0081). Such a story is
 * still listed and linked, but never shown with a face, and never the reason an actor is
 * ranked: a wrong match there would tie a real person to an accusation or an illness (GDPR
 * art. 9 and 10, Code civil art. 9). Matched on whole words in the headline and summary;
 * erring towards "sensitive" only costs a photo.
 */
public final class SensitiveTopic {

    private static final Pattern WORDS = Pattern.compile("\\b(?:"
            // Crime and the courts
            + "arrest(?:s|ed)?|charged|charges|indict(?:ed|ment)|convict(?:ed|ion)|sentenced|jail(?:ed)?"
            + "|prison|police|lawsuits?|sues|sued|suing|trial|guilty|plea|assault(?:ed)?|abuse[ds]?|harass(?:ed|ment)?"
            + "|misconduct|rape|raped|sexual|stalk(?:er|ing)|restraining order|DUI|DWI|felony|custody|domestic violence"
            + "|allegations?|alleged(?:ly)?|accus(?:es|ed|er|ers|ation|ations)"
            // Health
            + "|diagnos(?:is|ed)|cancer|illness|ill|hospitali[sz]ed|surgery|stroke|overdose|rehab|addiction|sober|sobriety"
            + "|mental health|depression|anxiety|dementia|disease|disorder|health scare|terminal"
            // Sex life and private life
            + "|pregnan(?:t|cy)|baby bump|miscarriage|divorc(?:e|es|ed|ing)|split(?:s)? from|break ?up|broke up"
            + "|dating|girlfriend|boyfriend|affair|cheat(?:ed|ing)|engaged|engagement|romance with|relationship"
            + "|comes out|came out|coming out|sexuality"
            + ")\\b", Pattern.CASE_INSENSITIVE);

    private SensitiveTopic() {}

    /** True when the headline or the summary names one of these topics. */
    public static boolean in(String title, String summary) {
        return matches(title) || matches(summary);
    }

    private static boolean matches(String text) {
        return text != null && WORDS.matcher(text).find();
    }
}
