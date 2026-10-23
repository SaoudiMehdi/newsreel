package readapi.infrastructure.wikimedia;

import readapi.infrastructure.config.UserAgent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import readapi.domain.port.PageviewSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * {@link PageviewSource} over Wikimedia's APIs (ADR-0080): the pageviews "top" endpoint, whose
 * data is CC0, and the English Wikipedia API for each article's Wikidata item. Called by this
 * server only, one request at a time, with the descriptive User-Agent Wikimedia asks for. A
 * failure is an empty answer: the list is a nice-to-have, never a reason for a page to fail.
 */
@Component
@Profile("!dev")
class WikimediaPageviewSource implements PageviewSource {

    private static final Logger log = LoggerFactory.getLogger(WikimediaPageviewSource.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String USER_AGENT = UserAgent.of("read-api");
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyy/MM/dd");
    /** Titles per Wikipedia API request: its limit for normal clients. */
    static final int TITLES_PER_REQUEST = 50;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER).build();

    @Override
    public List<TopArticle> topArticles(LocalDate day) {
        JsonNode root = get(URI.create("https://wikimedia.org/api/rest_v1/metrics/pageviews/top/en.wikipedia.org/all-access/"
                + day.format(DAY)));
        return root == null ? List.of() : parseTop(root);
    }

    @Override
    public Map<String, String> wikidataIds(List<String> titles) {
        Map<String, String> out = new HashMap<>();
        for (int i = 0; i < titles.size(); i += TITLES_PER_REQUEST) {
            List<String> batch = titles.subList(i, Math.min(titles.size(), i + TITLES_PER_REQUEST));
            String joined = String.join("|", batch.stream().map(t -> t.replace('_', ' ')).toList());
            JsonNode root = get(URI.create("https://en.wikipedia.org/w/api.php?action=query&format=json&formatversion=2"
                    + "&prop=pageprops&ppprop=wikibase_item&redirects=1&titles="
                    + URLEncoder.encode(joined, StandardCharsets.UTF_8)));
            if (root != null) out.putAll(parseIds(root, batch));
        }
        return out;
    }

    /** The top endpoint's articles, in its order. */
    static List<TopArticle> parseTop(JsonNode root) {
        List<TopArticle> out = new ArrayList<>();
        for (JsonNode a : root.path("items").path(0).path("articles")) {
            String title = a.path("article").asString("");
            long views = a.path("views").asLong(0);
            if (!title.isEmpty() && views > 0) out.add(new TopArticle(title, views));
        }
        return out;
    }

    /** Each asked title → its page's Wikidata item, through Wikipedia's normalisations and redirects. */
    static Map<String, String> parseIds(JsonNode root, List<String> asked) {
        Map<String, String> follow = new HashMap<>();
        for (JsonNode n : root.path("query").path("normalized")) follow.put(n.path("from").asString(""), n.path("to").asString(""));
        for (JsonNode n : root.path("query").path("redirects")) follow.put(n.path("from").asString(""), n.path("to").asString(""));
        Map<String, String> byTitle = new HashMap<>();
        for (JsonNode page : root.path("query").path("pages")) {
            String item = page.path("pageprops").path("wikibase_item").asString("");
            if (item.matches("Q\\d{1,12}")) byTitle.put(page.path("title").asString(""), item);
        }
        Map<String, String> out = new HashMap<>();
        for (String title : asked) {
            String t = title.replace('_', ' ');
            for (int hops = 0; hops < 3 && follow.containsKey(t); hops++) t = follow.get(t);
            String item = byTitle.get(t);
            if (item != null) out.put(title, item);
        }
        return out;
    }

    private JsonNode get(URI uri) {
        try {
            HttpRequest request = HttpRequest.newBuilder(uri).timeout(TIMEOUT).header("User-Agent", USER_AGENT)
                    .header("Accept", "application/json").GET().build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() == 404) return null;   // a day not published yet
            if (response.statusCode() != 200) {
                log.warn("Wikimedia answered {} for {}", response.statusCode(), uri.getPath());
                return null;
            }
            return JSON.readTree(response.body());
        } catch (IOException | RuntimeException e) {
            log.warn("Wikimedia unreachable for {}: {}", uri.getPath(), e.toString());
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }
}
