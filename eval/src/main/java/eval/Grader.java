package eval;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Grades one prediction against the gold labels, per (article, candidate) link, and
 * aggregates links into the phase-0 metrics. Pure code: no I/O, no API.
 */
public final class Grader {

    public static final String SUBJECT = "subject";
    public static final String NOT_THIS_PERSON = "not_this_person";
    /** Role recorded when the prediction left a candidate out. Always counts as wrong. */
    public static final String MISSING = "missing";

    /** Gold labels for one case. */
    public record Gold(Map<String, String> roles, String category, Set<String> altCategories, boolean borderline) {}

    /** What a method predicted for one case. {@code category} is null for methods that don't classify. */
    public record Prediction(Map<String, String> roles, String category, Map<String, String> evidence) {}

    public record Link(String idActor, String gold, String predicted, boolean borderline) {
        boolean goldSubject() { return SUBJECT.equals(gold); }
        boolean predSubject() { return SUBJECT.equals(predicted); }
    }

    public record CaseGrade(List<Link> links, Boolean categoryCorrect, int evidenceVerbatim, int evidenceTotal,
                            int unknownIds) {
        public double roleAccuracy() {
            return links.isEmpty() ? 0 : links.stream().filter(l -> l.gold.equals(l.predicted)).count() / (double) links.size();
        }
    }

    public record Metrics(int links, double subjectPrecision, double subjectRecall, double nonSubjectFiltered,
                          double namesakeRecall, int namesakes, double roleAccuracy, Double categoryAccuracy,
                          Double evidenceVerbatim, int unknownIds) {}

    private Grader() {}

    public static CaseGrade grade(Gold gold, Prediction p, String title, String summary) {
        List<Link> links = new ArrayList<>();
        for (Map.Entry<String, String> g : gold.roles().entrySet()) {
            links.add(new Link(g.getKey(), g.getValue(), p.roles().getOrDefault(g.getKey(), MISSING), gold.borderline()));
        }
        int unknown = (int) p.roles().keySet().stream().filter(id -> !gold.roles().containsKey(id)).count();
        Boolean category = p.category() == null ? null
                : p.category().equals(gold.category()) || gold.altCategories().contains(p.category());
        int verbatim = 0, total = 0;
        if (p.evidence() != null) {
            String text = normalise(title) + "\n" + normalise(summary);
            for (String quote : p.evidence().values()) {
                total++;
                String q = normalise(quote);
                if (!q.isEmpty() && text.contains(q)) verbatim++;
            }
        }
        return new CaseGrade(links, category, verbatim, total, unknown);
    }

    /** Aggregates cases; with {@code clearOnly}, borderline cases are left out. */
    public static Metrics metrics(List<CaseGrade> cases, boolean clearOnly) {
        int tp = 0, fp = 0, fn = 0, tn = 0, ns = 0, nsHit = 0, correct = 0, n = 0;
        int cat = 0, catN = 0, ev = 0, evN = 0, unknown = 0;
        for (CaseGrade c : cases) {
            boolean border = !c.links().isEmpty() && c.links().get(0).borderline();
            if (clearOnly && border) continue;
            for (Link l : c.links()) {
                n++;
                if (l.gold().equals(l.predicted())) correct++;
                if (l.goldSubject() && l.predSubject()) tp++;
                else if (!l.goldSubject() && l.predSubject()) fp++;
                else if (l.goldSubject()) fn++;
                else tn++;
                if (NOT_THIS_PERSON.equals(l.gold())) { ns++; if (NOT_THIS_PERSON.equals(l.predicted())) nsHit++; }
            }
            if (c.categoryCorrect() != null) { catN++; if (c.categoryCorrect()) cat++; }
            ev += c.evidenceVerbatim(); evN += c.evidenceTotal();
            unknown += c.unknownIds();
        }
        return new Metrics(n, ratio(tp, tp + fp), ratio(tp, tp + fn), ratio(tn, tn + fp), ratio(nsHit, ns), ns,
                ratio(correct, n), catN == 0 ? null : ratio(cat, catN), evN == 0 ? null : ratio(ev, evN), unknown);
    }

    /** Collapses whitespace and unifies quote and dash variants, so a faithful quote isn't failed on typography. */
    static String normalise(String s) {
        if (s == null) return "";
        return s.replaceAll("[‘’‛′]", "'")
                .replaceAll("[“”‟″]", "\"")
                .replaceAll("[–—]", "-")
                .replace(' ', ' ')
                .replaceAll("\\s+", " ")
                .trim()
                .toLowerCase();
    }

    private static double ratio(int a, int b) {
        return b == 0 ? Double.NaN : a / (double) b;
    }
}
