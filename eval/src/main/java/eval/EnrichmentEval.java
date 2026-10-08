package eval;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.core.JsonValue;
import com.anthropic.models.messages.CacheControlEphemeral;
import com.anthropic.models.messages.JsonOutputFormat;
import com.anthropic.models.messages.Message;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.OutputConfig;
import com.anthropic.models.messages.TextBlockParam;
import com.anthropic.models.messages.ThinkingConfigAdaptive;
import com.anthropic.models.messages.Usage;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * ADR-0038 phase 0 runner: compares name-only matching, a headline heuristic and Claude on
 * the collected cases, graded against the gold labels.
 *
 * <pre>
 *   --report                 baselines + every model already run (no API call)
 *   --model claude-opus-5    run that model on every case not yet in its results, then report
 *   --limit N                only the first N cases (a pilot)
 *   --dry-run                print the first request and stop (no API call)
 * </pre>
 *
 * Results go to {@code <flow>/runs/<model>/}: {@code results.jsonl} (one row per case,
 * written as each finishes, so a rerun resumes), {@code traces/<case>.json} and
 * {@code errors.jsonl} (attempts that produced nothing to score). Needs ANTHROPIC_API_KEY
 * for --model only.
 */
public final class EnrichmentEval {

    /** List prices, USD per million tokens (input, output). Cache writes 1.25x input, reads 0.1x. */
    private static final Map<String, double[]> PRICES = Map.of(
            "claude-opus-5", new double[]{5, 25},
            "claude-sonnet-5", new double[]{2, 10},
            "claude-haiku-4-5", new double[]{1, 5});

    private record Case(String id, JSONObject article, JSONArray candidates, Grader.Gold gold) {}

    public static void main(String[] args) throws Exception {
        List<String> a = List.of(args);
        Path flow = Path.of(value(a, "--flow", "eval/data"));
        int limit = Integer.parseInt(value(a, "--limit", "0"));
        List<Case> cases = load(flow);
        if (limit > 0) cases = cases.subList(0, Math.min(limit, cases.size()));
        System.out.printf("%d cases, %d links%n", cases.size(), cases.stream().mapToInt(c -> c.gold().roles().size()).sum());

        String model = value(a, "--model", null);
        if (a.contains("--dry-run")) {
            Case c = cases.get(0);
            System.out.println("--- system (" + EnrichmentPrompt.SYSTEM.length() + " chars) ---\n" + EnrichmentPrompt.SYSTEM);
            System.out.println("--- user ---\n" + EnrichmentPrompt.userMessage(c.article(), c.candidates()));
            System.out.println("--- schema ---\n" + new JSONObject(EnrichmentPrompt.SCHEMA).toString(2));
            return;
        }
        if (model != null) run(flow, cases, model, Integer.parseInt(value(a, "--threads", "4")));
        report(flow, cases);
    }

    // ---------------------------------------------------------------- run

    private static void run(Path flow, List<Case> cases, String model, int threads) throws Exception {
        if (!PRICES.containsKey(model)) throw new IllegalArgumentException("no price for " + model + "; add it to PRICES");
        Path dir = flow.resolve("runs").resolve(model);
        Files.createDirectories(dir.resolve("traces"));
        Path results = dir.resolve("results.jsonl");
        Set<String> done = rows(results).stream().map(r -> r.getString("caseId")).collect(Collectors.toSet());
        List<Case> todo = cases.stream().filter(c -> !done.contains(c.id())).toList();
        System.out.printf("%s: %d already done, %d to run%n", model, done.size(), todo.size());
        if (todo.isEmpty()) return;

        AnthropicClient client = AnthropicOkHttpClient.builder()
                .fromEnv()
                .maxRetries(4)
                .timeout(Duration.ofSeconds(120))
                .build();
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        long start = System.nanoTime();
        for (Case c : todo) {
            pool.submit(() -> {
                try {
                    runCase(client, model, c, dir);
                } catch (Exception e) {
                    append(dir.resolve("errors.jsonl"), new JSONObject()
                            .put("caseId", c.id()).put("at", Instant.now().toString())
                            .put("failure", e.getClass().getSimpleName()).put("message", String.valueOf(e.getMessage())));
                    System.out.printf("  error %s: %s%n", c.id().substring(0, 8), e);
                }
            });
        }
        pool.shutdown();
        pool.awaitTermination(1, TimeUnit.HOURS);
        client.close();
        System.out.printf("%s: finished in %.0f s%n", model, (System.nanoTime() - start) / 1e9);
    }

    private static void runCase(AnthropicClient client, String model, Case c, Path dir) throws IOException {
        String user = EnrichmentPrompt.userMessage(c.article(), c.candidates());
        MessageCreateParams params = MessageCreateParams.builder()
                .model(model)
                .maxTokens(8000L)
                .thinking(ThinkingConfigAdaptive.builder().build())
                .outputConfig(OutputConfig.builder()
                        .effort(OutputConfig.Effort.LOW)
                        .format(JsonOutputFormat.builder().schema(schema()).build())
                        .build())
                .systemOfTextBlockParams(List.of(TextBlockParam.builder()
                        .text(EnrichmentPrompt.SYSTEM)
                        .cacheControl(CacheControlEphemeral.builder().build())
                        .build()))
                .addUserMessage(user)
                .build();

        long t0 = System.nanoTime();
        Message response = client.messages().create(params);
        double latency = (System.nanoTime() - t0) / 1e9;

        String served = response.model().asString();
        if (!served.startsWith(model)) throw new IllegalStateException("asked for " + model + ", served " + served);
        String stop = response.stopReason().map(r -> r.asString()).orElse("none");
        String text = response.content().stream().flatMap(b -> b.text().stream()).map(t -> t.text())
                .collect(Collectors.joining());

        JSONObject row = new JSONObject()
                .put("caseId", c.id())
                .put("model", served)
                .put("promptVersion", EnrichmentPrompt.VERSION)
                .put("stop_reason", stop)
                .put("latency_s", latency)
                .put("usage", usage(response.usage()))
                .put("borderline", c.gold().borderline());

        if ("refusal".equals(stop)) {
            row.put("status", "refused");
        } else if ("max_tokens".equals(stop)) {
            row.put("status", "truncated");
        } else {
            JSONObject out = new JSONObject(text);
            Grader.Prediction p = prediction(out);
            Grader.CaseGrade g = Grader.grade(c.gold(), p, c.article().optString("title"), c.article().optString("summary"));
            row.put("status", "ok").put("output", out).put("grade", grade(g));
        }
        JSONArray trace = new JSONArray()
                .put(new JSONObject().put("role", "system").put("content", EnrichmentPrompt.SYSTEM))
                .put(new JSONObject().put("role", "user").put("content", user))
                .put(new JSONObject().put("role", "assistant").put("content", text));
        Files.writeString(dir.resolve("traces").resolve(c.id() + ".json"), trace.toString(2), StandardCharsets.UTF_8);
        append(dir.resolve("results.jsonl"), row);
        System.out.printf("  %s %-9s %.1fs%n", c.id().substring(0, 8), row.getString("status"), latency);
    }

    private static JsonOutputFormat.Schema schema() {
        JsonOutputFormat.Schema.Builder b = JsonOutputFormat.Schema.builder();
        new JSONObject(EnrichmentPrompt.SCHEMA).toMap().forEach((k, v) -> b.putAdditionalProperty(k, JsonValue.from(v)));
        return b.build();
    }

    private static JSONObject usage(Usage u) {
        return new JSONObject()
                .put("input_tokens", u.inputTokens())
                .put("output_tokens", u.outputTokens())
                .put("cache_read_input_tokens", u.cacheReadInputTokens().orElse(0L))
                .put("cache_creation_input_tokens", u.cacheCreationInputTokens().orElse(0L));
    }

    static Grader.Prediction prediction(JSONObject out) {
        Map<String, String> roles = new LinkedHashMap<>(), evidence = new LinkedHashMap<>();
        JSONArray cs = out.optJSONArray("candidates");
        for (int i = 0; cs != null && i < cs.length(); i++) {
            JSONObject c = cs.getJSONObject(i);
            roles.put(c.getString("idActor"), c.getString("role"));
            evidence.put(c.getString("idActor"), c.optString("evidence"));
        }
        return new Grader.Prediction(roles, out.optString("category", null), evidence);
    }

    private static JSONObject grade(Grader.CaseGrade g) {
        JSONObject links = new JSONObject();
        for (Grader.Link l : g.links()) links.put(l.idActor(), new JSONObject().put("gold", l.gold()).put("predicted", l.predicted()));
        return new JSONObject()
                .put("role_accuracy", g.roleAccuracy())
                .put("category", g.categoryCorrect() == null ? JSONObject.NULL : (g.categoryCorrect() ? 1 : 0))
                .put("evidence_verbatim", g.evidenceTotal() == 0 ? JSONObject.NULL : g.evidenceVerbatim() / (double) g.evidenceTotal())
                .put("unknown_ids", g.unknownIds())
                .put("links", links);
    }

    // ---------------------------------------------------------------- report

    private static void report(Path flow, List<Case> cases) throws IOException {
        Map<String, List<Grader.CaseGrade>> methods = new LinkedHashMap<>();
        methods.put("name-only (today)", cases.stream().map(c -> Grader.grade(c.gold(), nameOnly(c), "", "")).toList());
        methods.put("headline heuristic", cases.stream().map(c -> Grader.grade(c.gold(), headline(c), "", "")).toList());
        methods.put("rules (ADR-0039)", cases.stream().map(c -> Grader.grade(c.gold(), rules(c), "", "")).toList());

        Map<String, Case> byId = cases.stream().collect(Collectors.toMap(Case::id, c -> c));
        List<String> costLines = new ArrayList<>();
        Path runs = flow.resolve("runs");
        if (Files.isDirectory(runs)) {
            try (var dirs = Files.list(runs)) {
                for (Path d : dirs.sorted().toList()) {
                    String model = d.getFileName().toString();
                    List<JSONObject> rows = rows(d.resolve("results.jsonl")).stream()
                            .filter(r -> byId.containsKey(r.getString("caseId"))).toList();
                    if (rows.isEmpty()) continue;
                    List<Grader.CaseGrade> grades = new ArrayList<>();
                    int refused = 0, truncated = 0;
                    for (JSONObject r : rows) {
                        switch (r.getString("status")) {
                            case "refused" -> refused++;
                            case "truncated" -> truncated++;
                            default -> {
                                Case c = byId.get(r.getString("caseId"));
                                grades.add(Grader.grade(c.gold(), prediction(r.getJSONObject("output")),
                                        c.article().optString("title"), c.article().optString("summary")));
                            }
                        }
                    }
                    methods.put(model, grades);
                    costLines.add(cost(model, rows, refused, truncated, errors(d.resolve("errors.jsonl"))));
                }
            }
        }

        StringBuilder md = new StringBuilder();
        md.append("# Phase 0 results\n\n").append(cases.size()).append(" cases. Gold: ")
                .append("labels by claude-opus-5-5 under policy v1.\n\n");
        for (boolean clear : new boolean[]{true, false}) {
            md.append(clear ? "## Clear cases (headline)\n\n" : "## All cases, borderline included\n\n");
            md.append("| Method | Links | Subject precision | Subject recall | Non-subjects filtered | Namesakes caught | Role accuracy | Category | Evidence verbatim |\n");
            md.append("|---|---|---|---|---|---|---|---|---|\n");
            for (var e : methods.entrySet()) {
                Grader.Metrics m = Grader.metrics(e.getValue(), clear);
                md.append(String.format(Locale.ROOT, "| %s | %d | %s | %s | %s | %s | %s | %s | %s |%n", e.getKey(), m.links(),
                        pct(m.subjectPrecision()), pct(m.subjectRecall()), pct(m.nonSubjectFiltered()),
                        m.namesakes() == 0 ? "-" : pct(m.namesakeRecall()) + " of " + m.namesakes(),
                        pct(m.roleAccuracy()), m.categoryAccuracy() == null ? "-" : pct(m.categoryAccuracy()),
                        m.evidenceVerbatim() == null ? "-" : pct(m.evidenceVerbatim())));
            }
            md.append('\n');
        }
        if (!costLines.isEmpty()) {
            md.append("## Cost and latency (measured)\n\n| Model | Cases | Refused | Truncated | Errors | Cost/case | Latency p50 / p95 | Cache reads |\n|---|---|---|---|---|---|---|---|\n");
            costLines.forEach(md::append);
            md.append('\n');
        }
        md.append(String.format(Locale.ROOT, "Noise: with %d links, a rate near 60%% has a 95%% interval of about +/-%.0f points.%n",
                methods.values().iterator().next().stream().mapToInt(c -> c.links().size()).sum(),
                100 * 1.96 * Math.sqrt(0.24 / Math.max(1, methods.values().iterator().next().stream().mapToInt(c -> c.links().size()).sum()))));
        Files.writeString(flow.resolve("summary.md"), md, StandardCharsets.UTF_8);
        System.out.println(md);
    }

    private static String cost(String model, List<JSONObject> rows, int refused, int truncated, int errors) {
        double[] p = PRICES.getOrDefault(model.replaceAll("-\\d{8}$", ""), new double[]{Double.NaN, Double.NaN});
        double usd = 0, cacheRead = 0, inputAll = 0;
        List<Double> lat = new ArrayList<>();
        for (JSONObject r : rows) {
            JSONObject u = r.getJSONObject("usage");
            double in = u.getLong("input_tokens"), out = u.getLong("output_tokens");
            double cr = u.getLong("cache_read_input_tokens"), cw = u.getLong("cache_creation_input_tokens");
            usd += (in * p[0] + cw * p[0] * 1.25 + cr * p[0] * 0.1 + out * p[1]) / 1e6;
            cacheRead += cr;
            inputAll += in + cr + cw;
            lat.add(r.getDouble("latency_s"));
        }
        lat.sort(Double::compare);
        return String.format(Locale.ROOT, "| %s | %d | %d | %d | %d | $%.4f | %.1f s / %.1f s | %.0f%% of input |%n",
                model, rows.size(), refused, truncated, errors, usd / rows.size(),
                lat.get(lat.size() / 2), lat.get(Math.min(lat.size() - 1, (int) Math.ceil(lat.size() * 0.95) - 1)),
                inputAll == 0 ? 0 : 100 * cacheRead / inputAll);
    }

    /** Today's pipeline: every name match is stored as news about the actor. */
    static Grader.Prediction nameOnly(Case c) {
        Map<String, String> roles = new HashMap<>();
        c.gold().roles().keySet().forEach(id -> roles.put(id, Grader.SUBJECT));
        return new Grader.Prediction(roles, null, null);
    }

    /** A free heuristic: subject when the full name is in the headline, otherwise mentioned. */
    static Grader.Prediction headline(Case c) {
        String title = Grader.normalise(c.article().optString("title"));
        Map<String, String> roles = new HashMap<>();
        for (int i = 0; i < c.candidates().length(); i++) {
            JSONObject cand = c.candidates().getJSONObject(i);
            roles.put(cand.getString("idActor"), title.contains(Grader.normalise(cand.getString("name"))) ? Grader.SUBJECT : "mentioned");
        }
        return new Grader.Prediction(roles, null, null);
    }

    /** The production classifier (ADR-0039), run through the real NameIndex built from this case's candidates. */
    static Grader.Prediction rules(Case c) {
        matcher.NameIndex index = new matcher.NameIndex();
        for (int i = 0; i < c.candidates().length(); i++) {
            JSONObject cand = c.candidates().getJSONObject(i);
            index.put(cand.getString("idActor"), cand.getString("name"), cand.optInt("sitelinks"));
        }
        Map<String, matcher.RoleClassifier.Role> kept = matcher.RoleClassifier.classify(
                index.match(c.article().optString("title")), index.match(c.article().optString("summary")), index);
        Map<String, String> roles = new HashMap<>();
        for (String id : c.gold().roles().keySet()) {
            matcher.RoleClassifier.Role r = kept.get(id);
            roles.put(id, r == null ? Grader.NOT_THIS_PERSON : r.value());
        }
        return new Grader.Prediction(roles, null, null);
    }

    // ---------------------------------------------------------------- io

    private static List<Case> load(Path flow) throws IOException {
        Map<String, Grader.Gold> gold = new HashMap<>();
        for (JSONObject g : rows(flow.resolve("cases").resolve("gold.jsonl"))) {
            Map<String, String> roles = new LinkedHashMap<>();
            g.getJSONObject("roles").toMap().forEach((k, v) -> roles.put(k, (String) v));
            Set<String> alts = new LinkedHashSet<>();
            g.getJSONArray("altCategories").forEach(x -> alts.add((String) x));
            gold.put(g.getString("caseId"), new Grader.Gold(roles, g.getString("category"), alts, g.optBoolean("borderline")));
        }
        List<Case> cases = new ArrayList<>();
        for (JSONObject c : rows(flow.resolve("cases").resolve("live.jsonl"))) {
            Grader.Gold g = gold.get(c.getString("caseId"));
            if (g != null) cases.add(new Case(c.getString("caseId"), c.getJSONObject("article"), c.getJSONArray("candidates"), g));
        }
        if (cases.isEmpty() && !gold.isEmpty()) {
            // The labels are published, the article text isn't (eval/README.md): stop rather than
            // grade nothing and overwrite summary.md with empty tables.
            throw new IllegalStateException(gold.size() + " labels but no matching cases in "
                    + flow.resolve("cases").resolve("live.jsonl") + ". Article headlines and summaries aren't"
                    + " published with this repository; collect your own cases with CaseCollector and label"
                    + " them (see eval/README.md).");
        }
        return cases;
    }

    private static List<JSONObject> rows(Path file) throws IOException {
        if (!Files.exists(file)) return List.of();
        return Files.readAllLines(file, StandardCharsets.UTF_8).stream().filter(l -> !l.isBlank()).map(JSONObject::new).toList();
    }

    private static int errors(Path file) throws IOException {
        return rows(file).size();
    }

    private static synchronized void append(Path file, JSONObject row) {
        try {
            Files.writeString(file, row + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    private static String value(List<String> args, String flag, String dflt) {
        int i = args.indexOf(flag);
        return i >= 0 && i + 1 < args.size() ? args.get(i + 1) : dflt;
    }

    private static String pct(double v) {
        return Double.isNaN(v) ? "-" : String.format(Locale.ROOT, "%.0f%%", 100 * v);
    }

    private EnrichmentEval() {}
}
