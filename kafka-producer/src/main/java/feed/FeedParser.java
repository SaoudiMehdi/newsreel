package feed;

import com.newsreel.common.model.Article;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Parses an RSS 2.0 or Atom document into {@link Article}s (ADR-0033). Keeps only what the
 * feed publishes: title, link, summary (HTML stripped, capped) and publication time.
 * Items without a title or an http(s) link are dropped.
 */
public final class FeedParser {

    static final int MAX_SUMMARY_LENGTH = 1000;

    private static final Pattern TAG = Pattern.compile("<[^>]*>");
    private static final Pattern ENTITY = Pattern.compile("&(#x[0-9a-fA-F]+|#[0-9]+|[a-zA-Z]+);");
    private static final Map<String, String> NAMED_ENTITIES = Map.of(
            "amp", "&", "lt", "<", "gt", ">", "quot", "\"", "apos", "'", "nbsp", " ",
            "rsquo", "’", "lsquo", "‘", "rdquo", "”", "ldquo", "“");

    private FeedParser() {}

    /**
     * @param source   short name of the feed, e.g. {@code variety.com}
     * @param fetchedAt used as publication time for items that carry none
     */
    public static List<Article> parse(String source, byte[] xml, Instant fetchedAt) throws Exception {
        Document doc = secureFactory().newDocumentBuilder().parse(new ByteArrayInputStream(xml));
        String root = doc.getDocumentElement().getNodeName();
        List<Article> articles = new ArrayList<>();
        if ("feed".equals(root)) { // Atom
            for (Element entry : elements(doc.getDocumentElement(), "entry")) {
                String published = firstNonNull(childText(entry, "published"), childText(entry, "updated"));
                add(articles, source, atomLink(entry), childText(entry, "title"),
                        firstNonNull(childText(entry, "summary"), childText(entry, "content")),
                        isoInstant(published), fetchedAt);
            }
        } else { // RSS 2.0: <rss><channel><item>
            NodeList items = doc.getElementsByTagName("item");
            for (int i = 0; i < items.getLength(); i++) {
                Element item = (Element) items.item(i);
                add(articles, source, firstNonNull(childText(item, "link"), permalinkGuid(item)),
                        childText(item, "title"), childText(item, "description"),
                        rfc1123Instant(childText(item, "pubDate")), fetchedAt);
            }
        }
        return articles;
    }

    private static void add(List<Article> out, String source, String link, String title, String summary,
                            Instant published, Instant fetchedAt) {
        if (link == null || title == null) return;
        link = link.trim();
        if (!link.startsWith("http://") && !link.startsWith("https://")) return;
        String cleanTitle = plainText(title);
        if (cleanTitle.isEmpty()) return;
        String cleanSummary = summary == null ? "" : plainText(summary);
        if (cleanSummary.length() > MAX_SUMMARY_LENGTH) cleanSummary = cleanSummary.substring(0, MAX_SUMMARY_LENGTH);
        Instant when = (published != null ? published : fetchedAt).truncatedTo(ChronoUnit.SECONDS);
        out.add(Article.of(link, cleanTitle, cleanSummary, source, when.toString()));
    }

    /** Strips tags, decodes HTML entities (feeds often double-encode inside CDATA), collapses whitespace. */
    static String plainText(String html) {
        String text = TAG.matcher(html).replaceAll(" ");
        Matcher m = ENTITY.matcher(text);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            String e = m.group(1);
            String decoded;
            if (e.startsWith("#x") || e.startsWith("#X")) decoded = codePoint(e.substring(2), 16);
            else if (e.startsWith("#")) decoded = codePoint(e.substring(1), 10);
            else decoded = NAMED_ENTITIES.get(e);
            m.appendReplacement(out, Matcher.quoteReplacement(decoded != null ? decoded : m.group()));
        }
        m.appendTail(out);
        return out.toString().replace(' ', ' ').replaceAll("\\s+", " ").trim();
    }

    private static String codePoint(String digits, int radix) {
        try {
            return new String(Character.toChars(Integer.parseInt(digits, radix)));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    static Instant rfc1123Instant(String value) {
        if (value == null) return null;
        try {
            // The weekday is redundant, and the parser rejects one that doesn't match the
            // date; feeds occasionally get it wrong, so drop it rather than lose the date.
            String withoutWeekday = value.trim().replaceFirst("^[A-Za-z]{3},\\s*", "");
            return ZonedDateTime.parse(withoutWeekday, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    static Instant isoInstant(String value) {
        if (value == null) return null;
        try {
            return OffsetDateTime.parse(value.trim()).toInstant();
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private static String atomLink(Element entry) {
        String fallback = null;
        for (Element link : elements(entry, "link")) {
            String rel = link.getAttribute("rel");
            if (rel.isEmpty() || "alternate".equals(rel)) return link.getAttribute("href");
            if (fallback == null) fallback = link.getAttribute("href");
        }
        return fallback;
    }

    private static String permalinkGuid(Element item) {
        for (Element guid : elements(item, "guid")) {
            if (!"false".equalsIgnoreCase(guid.getAttribute("isPermaLink"))) return guid.getTextContent();
        }
        return null;
    }

    /** Direct children only, so e.g. a channel's title isn't mistaken for an item's. */
    private static List<Element> elements(Element parent, String tag) {
        List<Element> out = new ArrayList<>();
        for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element e && tag.equals(e.getNodeName())) out.add(e);
        }
        return out;
    }

    private static String childText(Element parent, String tag) {
        List<Element> found = elements(parent, tag);
        if (found.isEmpty()) return null;
        String text = found.get(0).getTextContent();
        return text == null || text.isBlank() ? null : text;
    }

    private static String firstNonNull(String a, String b) {
        return a != null ? a : b;
    }

    /** No DOCTYPE, no external entities: a hostile feed can't read local files or make requests (XXE). */
    private static DocumentBuilderFactory secureFactory() throws Exception {
        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        f.setFeature("http://xml.org/sax/features/external-general-entities", false);
        f.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        f.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        f.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        f.setXIncludeAware(false);
        f.setExpandEntityReferences(false);
        return f;
    }
}
