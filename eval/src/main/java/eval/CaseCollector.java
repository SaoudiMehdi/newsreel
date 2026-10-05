package eval;

import com.imdb.common.model.Actor;
import com.imdb.common.model.Article;
import feed.FeedFetcher;
import feed.FeedParser;
import index.ActorIndexParser;
import index.SparqlClient;
import index.WikidataActorQuery;
import matcher.NameIndex;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.net.URI;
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
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * ADR-0038 phase 0: collects real matched articles as eval cases. Run it every few hours
 * for a few days; feeds only show their latest ~10 items, so one run is a snapshot.
 *
 * Each run: build the actor index (IndexSync's query + parser, via QLever), poll the same
 * feeds as FeedPoller, match with NameIndex, and append every *new* matched article to
 * {@code cases/live.jsonl} with its candidate actors and their Wikidata descriptions.
 * Articles already collected (same id) are never written twice. Costs nothing: no Kafka,
 * no Cassandra, no Claude.
 *
 * Usage: {@code mvn -q exec:java -Dexec.mainClass=eval.CaseCollector -Dexec.args="<flow dir>"}
 */
public final class CaseCollector {

    private static final String QLEVER = "https://qlever.dev/api/wikidata";
    private static final String USER_AGENT =
            "imdb-streaming-pipeline eval CaseCollector (personal, non-commercial; ADR-0038 phase 0)";
    private static final List<String> FEEDS = List.of(
            "https://variety.com/feed/",
            "https://deadline.com/feed/",
            "https://www.hollywoodreporter.com/feed/",
            "https://www.indiewire.com/feed/",
            "https://collider.com/feed/",
            "https://screenrant.com/feed/",
            "https://www.etonline.com/news/rss");
    private static final int MAX_CANDIDATES = 8;

    private CaseCollector() {}

    public static void main(String[] args) throws Exception {
        Path flow = Path.of(args.length > 0 ? args[0] : ".claude/hillclimb/article-enrichment");
        Path out = flow.resolve("cases").resolve("live.jsonl");
        Files.createDirectories(out.getParent());
        Set<String> known = knownCaseIds(out);

        SparqlClient sparql = new SparqlClient(URI.create(QLEVER), USER_AGENT, Duration.ofSeconds(120));
        List<Actor> actors = ActorIndexParser.parse(sparql.select(WikidataActorQuery.build(5))).actors();
        NameIndex index = new NameIndex();
        Map<String, Actor> byId = new HashMap<>();
        for (Actor a : actors) {
            if (index.put(a.getId(), a.getName())) byId.put(a.getId(), a);
        }
        System.out.printf("index: %d actors, %d matchable%n", actors.size(), index.size());

        FeedFetcher fetcher = new FeedFetcher(USER_AGENT, Duration.ofSeconds(30));
        Map<String, Article> articles = new LinkedHashMap<>();
        for (String url : FEEDS) {
            String source = URI.create(url).getHost().replaceFirst("^www\\.", "");
            try {
                fetcher.fetch(url).ifPresent(body -> {
                    try {
                        for (Article a : FeedParser.parse(source, body, Instant.now())) articles.putIfAbsent(a.id(), a);
                    } catch (Exception e) {
                        System.out.printf("  %s: unparseable (%s)%n", source, e.getMessage());
                    }
                });
            } catch (Exception e) {
                System.out.printf("  %s: skipped (%s)%n", source, e);
            }
        }

        Map<Article, List<Actor>> matched = new LinkedHashMap<>();
        for (Article a : articles.values()) {
            if (known.contains(a.id())) continue;
            Set<String> ids = new LinkedHashSet<>(index.match(a.title()));
            ids.addAll(index.match(a.summary()));
            if (ids.isEmpty()) continue;
            matched.put(a, ids.stream().map(byId::get).limit(MAX_CANDIDATES).toList());
        }

        Set<String> qids = matched.values().stream().flatMap(List::stream)
                .map(Actor::getId).collect(Collectors.toSet()); // actor ids are Wikidata ids (ADR-0046)
        Map<String, String> descriptions = descriptions(sparql, qids);

        String now = Instant.now().toString();
        List<String> lines = new ArrayList<>();
        for (Map.Entry<Article, List<Actor>> e : matched.entrySet()) {
            lines.add(caseJson(e.getKey(), e.getValue(), descriptions, now).toString());
        }
        Files.write(out, lines, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        System.out.printf("feeds: %d articles; new matched cases: %d; total cases now: %d -> %s%n",
                articles.size(), lines.size(), known.size() + lines.size(), out);
    }

    static JSONObject caseJson(Article a, List<Actor> candidates, Map<String, String> descriptions, String collectedAt) {
        JSONArray cands = new JSONArray();
        for (Actor c : candidates) {
            cands.put(new JSONObject()
                    .put("idActor", c.getId())
                    .put("name", c.getName())
                    .put("description", descriptions.getOrDefault(c.getId(), ""))
                    .put("birthDate", c.getBirthDate())
                    .put("deathDate", c.getDeathDate() == null ? JSONObject.NULL : c.getDeathDate())
                    .put("wikidataId", c.getId()) // kept: the case format predates ADR-0046
                    .put("imdbId", c.getImdbId() == null ? JSONObject.NULL : c.getImdbId())
                    .put("sitelinks", c.getSitelinks()));
        }
        return new JSONObject()
                .put("caseId", a.id())
                .put("source", "live")
                .put("collectedAt", collectedAt)
                .put("article", new JSONObject(a.toJson()))
                .put("candidates", cands);
    }

    /** English description, else the language-neutral "mul" one, for each Wikidata item. */
    private static Map<String, String> descriptions(SparqlClient sparql, Set<String> qids) throws Exception {
        Map<String, String> out = new HashMap<>();
        if (qids.isEmpty()) return out;
        String values = qids.stream().map(q -> "wd:" + q).collect(Collectors.joining(" "));
        String query = """
                PREFIX wd: <http://www.wikidata.org/entity/>
                PREFIX schema: <http://schema.org/>
                SELECT ?p ?d WHERE { VALUES ?p { %s } ?p schema:description ?d . FILTER(LANG(?d) IN ("en", "mul")) }
                """.formatted(values);
        JSONArray rows = new JSONObject(sparql.select(query)).getJSONObject("results").getJSONArray("bindings");
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.getJSONObject(i);
            String uri = row.getJSONObject("p").getString("value");
            String qid = uri.substring(uri.lastIndexOf('/') + 1);
            JSONObject d = row.getJSONObject("d");
            boolean english = "en".equals(d.optString("xml:lang"));
            if (english || !out.containsKey(qid)) out.put(qid, d.getString("value"));
        }
        return out;
    }

    private static Set<String> knownCaseIds(Path file) throws IOException {
        Set<String> ids = new LinkedHashSet<>();
        if (!Files.exists(file)) return ids;
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            if (!line.isBlank()) ids.add(new JSONObject(line).getString("caseId"));
        }
        return ids;
    }
}
