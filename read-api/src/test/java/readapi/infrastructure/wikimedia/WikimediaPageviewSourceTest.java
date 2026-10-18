package readapi.infrastructure.wikimedia;

import org.junit.jupiter.api.Test;
import readapi.domain.port.PageviewSource.TopArticle;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** ADR-0080: Wikimedia's answers, as their APIs shape them. */
class WikimediaPageviewSourceTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    void theTopArticlesInOrder() {
        String top = """
                {"items":[{"project":"en.wikipedia","articles":[
                  {"article":"Main_Page","views":5000000,"rank":1},
                  {"article":"Anne_Hathaway","views":250000,"rank":2},
                  {"article":"Broken","views":0,"rank":3}]}]}
                """;
        assertEquals(List.of(new TopArticle("Main_Page", 5_000_000), new TopArticle("Anne_Hathaway", 250_000)),
                WikimediaPageviewSource.parseTop(JSON.readTree(top)));
    }

    @Test
    void titlesBecomeWikidataItemsThroughRedirects() {
        String query = """
                {"query":{
                  "normalized":[{"from":"anne Hathaway","to":"Anne Hathaway"}],
                  "redirects":[{"from":"Annie Hathaway","to":"Anne Hathaway"}],
                  "pages":[{"title":"Anne Hathaway","pageprops":{"wikibase_item":"Q36301"}},
                           {"title":"No Item"}]}}
                """;
        Map<String, String> ids = WikimediaPageviewSource.parseIds(JSON.readTree(query),
                List.of("anne_Hathaway", "Annie_Hathaway", "Anne_Hathaway", "No_Item"));
        assertEquals(Map.of("anne_Hathaway", "Q36301", "Annie_Hathaway", "Q36301", "Anne_Hathaway", "Q36301"), ids);
    }
}
