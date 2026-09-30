package eval;

import org.json.JSONObject;
import org.junit.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class GraderTest {

    private static final String TITLE = "Florence Pugh Thanks Tom Holland for Her ‘Spider-Man’ Casting";
    private static final String SUMMARY = "The Oscar nominee explained that 'The Odyssey' actor cited her.";
    private static final Grader.Gold GOLD = new Grader.Gold(
            Map.of("pugh", "subject", "holland43", "not_this_person", "holland96", "mentioned"),
            "casting", Set.of("interview"), false);

    @Test
    public void oracleScoresPerfectly() {
        Grader.CaseGrade g = Grader.grade(GOLD, new Grader.Prediction(GOLD.roles(), "casting",
                Map.of("pugh", "Florence Pugh Thanks", "holland43", "Tom Holland", "holland96", "Thanks Tom Holland")), TITLE, SUMMARY);
        Grader.Metrics m = Grader.metrics(List.of(g), false);
        assertEquals(1.0, m.roleAccuracy(), 0);
        assertEquals(1.0, m.subjectPrecision(), 0);
        assertEquals(1.0, m.nonSubjectFiltered(), 0);
        assertEquals(1.0, m.namesakeRecall(), 0);
        assertEquals(1.0, m.categoryAccuracy(), 0);
        assertEquals(1.0, m.evidenceVerbatim(), 0);
    }

    @Test
    public void nameOnlyKeepsEveryNonSubject() {
        Grader.CaseGrade g = Grader.grade(GOLD, new Grader.Prediction(
                Map.of("pugh", "subject", "holland43", "subject", "holland96", "subject"), null, null), TITLE, SUMMARY);
        Grader.Metrics m = Grader.metrics(List.of(g), false);
        assertEquals(1 / 3.0, m.subjectPrecision(), 1e-9);
        assertEquals(1.0, m.subjectRecall(), 0);
        assertEquals(0.0, m.nonSubjectFiltered(), 0);
        assertEquals(0.0, m.namesakeRecall(), 0);
        assertNull("a method without categories isn't scored on them", m.categoryAccuracy());
    }

    @Test
    public void missingCandidateIsWrongAndUnknownIdIsCounted() {
        Grader.CaseGrade g = Grader.grade(GOLD, new Grader.Prediction(
                Map.of("pugh", "subject", "holland96", "mentioned", "invented", "subject"), "other", Map.of()), TITLE, SUMMARY);
        assertEquals(2 / 3.0, g.roleAccuracy(), 1e-9);
        assertEquals(1, g.unknownIds());
        assertFalse(g.categoryCorrect());
    }

    @Test
    public void alternateCategoryIsAccepted() {
        assertTrue(Grader.grade(GOLD, new Grader.Prediction(GOLD.roles(), "interview", null), TITLE, SUMMARY).categoryCorrect());
    }

    @Test
    public void evidenceToleratesTypographyButNotParaphrase() {
        Grader.CaseGrade g = Grader.grade(GOLD, new Grader.Prediction(GOLD.roles(), "casting", Map.of(
                "pugh", "for Her 'Spider-Man' Casting",          // straight quotes for curly ones: accepted
                "holland43", "Pugh thanked Holland",              // paraphrase: rejected
                "holland96", "")), TITLE, SUMMARY);               // empty: rejected
        assertEquals(1, g.evidenceVerbatim());
        assertEquals(3, g.evidenceTotal());
    }

    @Test
    public void borderlineCasesAreLeftOutOfClearMetrics() {
        Grader.Gold border = new Grader.Gold(Map.of("x", "mentioned"), "other", Set.of(), true);
        Grader.CaseGrade g = Grader.grade(border, new Grader.Prediction(Map.of("x", "subject"), "other", null), "", "");
        assertEquals(0, Grader.metrics(List.of(g), true).links());
        assertEquals(1, Grader.metrics(List.of(g), false).links());
    }

    @Test
    public void schemaIsStrictAndMatchesTheLists() {
        JSONObject s = new JSONObject(EnrichmentPrompt.SCHEMA);
        assertFalse(s.getBoolean("additionalProperties"));
        JSONObject cand = s.getJSONObject("properties").getJSONObject("candidates").getJSONObject("items");
        assertFalse(cand.getBoolean("additionalProperties"));
        assertEquals(EnrichmentPrompt.ROLES, cand.getJSONObject("properties").getJSONObject("role").getJSONArray("enum").toList());
        assertEquals(12, s.getJSONObject("properties").getJSONObject("category").getJSONArray("enum").length());
    }

    @Test
    public void userMessageKeepsTheArticlesRealCharacters() {
        String msg = EnrichmentPrompt.userMessage(
                new JSONObject().put("title", "Mattel’s Kreiz — co-CEO […]").put("summary", ""),
                new org.json.JSONArray().put(new JSONObject().put("idActor", "nm1").put("name", "Alejandro González Iñárritu")
                        .put("description", "(1947–2016)")));
        assertTrue(msg.contains("Mattel’s Kreiz — co-CEO […]"));
        assertTrue(msg.contains("(1947–2016)"));
        assertFalse(msg.contains("\\u20"));
    }

    @Test
    public void predictionReadsTheModelOutput() {
        JSONObject out = new JSONObject("""
                {"candidates":[{"idActor":"pugh","role":"subject","confidence":0.9,"evidence":"Florence Pugh","sentiment":"positive"}],
                 "summary":"s","category":"casting","otherPeople":[],"works":[],"deathReported":false}""");
        Grader.Prediction p = EnrichmentEval.prediction(out);
        assertEquals("subject", p.roles().get("pugh"));
        assertEquals("casting", p.category());
        assertEquals("Florence Pugh", p.evidence().get("pugh"));
    }
}
