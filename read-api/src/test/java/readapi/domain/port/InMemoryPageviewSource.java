package readapi.domain.port;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Wikipedia's most-read articles, in memory: tests and the dev server (ADR-0080). */
public class InMemoryPageviewSource implements PageviewSource {

    public final Map<LocalDate, List<TopArticle>> top = new HashMap<>();
    public final Map<String, String> ids = new HashMap<>();
    public final List<String> calls = new ArrayList<>();

    @Override
    public List<TopArticle> topArticles(LocalDate day) {
        calls.add("top " + day);
        return top.getOrDefault(day, List.of());
    }

    @Override
    public Map<String, String> wikidataIds(List<String> titles) {
        calls.add("ids " + titles.size());
        Map<String, String> out = new HashMap<>();
        for (String t : titles) if (ids.containsKey(t)) out.put(t, ids.get(t));
        return out;
    }
}
