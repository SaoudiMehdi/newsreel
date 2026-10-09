package readapi.web;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ADR-0059: which paths are operator-only, decided on the routed path, not the raw URI.
 * The encodings that bypassed a raw-URI check are covered end to end by e2e stage 9, against
 * the real Tomcat, which does the decoding.
 */
class OperatorPortTest {

    @Test
    void operatorPathsWhateverTheirCase() {
        for (String p : new String[]{"/dead-letters.html", "/dead-letters.js", "/dead-letters.css", "/api/dead-letters",
                "/DEAD-LETTERS.html", "/API/Dead-Letters"}) {
            assertTrue(OperatorPort.isOperatorPath(p), p);
        }
        for (String p : new String[]{"/", "/index.html", "/news", "/api/news", "/api/born-today", "/site.css"}) {
            assertFalse(OperatorPort.isOperatorPath(p), p);
        }
    }

    @Test
    void thePathIsTheContainersNormalisedOneNotTheRawUri() {
        // What Tomcat hands over for "/api;a=b/dead%2dletters": a raw URI that hides the path,
        // and the decoded servlet path the router actually uses.
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api;a=b/dead%2dletters");
        request.setServletPath("/api/dead-letters");
        assertEquals("/api/dead-letters", OperatorPort.pathOf(request));
        assertTrue(OperatorPort.isOperatorPath(OperatorPort.pathOf(request)));
        request.setServletPath("");
        request.setPathInfo("/dead-letters.html");
        assertEquals("/dead-letters.html", OperatorPort.pathOf(request));
    }
}
