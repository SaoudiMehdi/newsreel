package readapi.infrastructure.commons;

import org.junit.jupiter.api.Test;
import readapi.domain.model.Photo;
import readapi.domain.port.PhotoSource;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** ADR-0065: what's taken from a Commons answer, and which URLs are ever fetched. */
class CommonsPhotoSourceTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** The shape of a real answer (2026-10-09), trimmed to the fields read. */
    private static String answer(String mime, String thumb, String licence, String artist, String licenceUrl) {
        return """
                {"query":{"pages":[{"ns":6,"title":"File:A.jpg","imageinfo":[{
                  "thumburl":"%s","thumbwidth":400,
                  "url":"https://upload.wikimedia.org/wikipedia/commons/d/da/A.jpg",
                  "descriptionurl":"https://commons.wikimedia.org/wiki/File:A.jpg",
                  "extmetadata":{
                    "Artist":{"value":%s,"source":"commons-desc-page"},
                    "LicenseShortName":{"value":"%s","source":"commons-desc-page"},
                    "LicenseUrl":{"value":"%s","source":"commons-desc-page"}},
                  "mime":"%s"}]}]}}
                """.formatted(thumb, JSON.writeValueAsString(artist), licence, licenceUrl, mime);
    }

    private static final String THUMB =
            "https://thumb.wikimedia.org/wikipedia/commons/thumb/d/da/A.jpg/500px-A.jpg?utm_source=commons.wikimedia.org";

    private static Optional<PhotoSource.Found> parse(String json) {
        return CommonsPhotoSource.parse(JSON.readTree(json));
    }

    @Test
    void aFileGivesItsThumbnailAndCredit() {
        PhotoSource.Found found = parse(answer("image/jpeg", THUMB, "CC BY-SA 4.0",
                "Ministry of culture, sports and Tourism- Lee Jeong-woo", "https://creativecommons.org/licenses/by-sa/4.0"))
                .orElseThrow();
        assertEquals(URI.create(THUMB), found.thumbnail());
        assertEquals(new Photo("Ministry of culture, sports and Tourism- Lee Jeong-woo", "CC BY-SA 4.0",
                "https://creativecommons.org/licenses/by-sa/4.0", "https://commons.wikimedia.org/wiki/File:A.jpg"),
                found.credit());
    }

    @Test
    void anAuthorLinkBecomesItsText() {
        Photo credit = parse(answer("image/jpeg", THUMB, "CC BY 2.0",
                "<a href=\"//www.flickr.com/people/x\" class=\"extiw\">Gage&nbsp;Skidmore</a> &amp; <b>Friends</b>&#33;", ""))
                .orElseThrow().credit();
        assertEquals("Gage Skidmore & Friends!", credit.author());
        assertNull(credit.licenceUrl(), "public-domain marks often have no URL");
    }

    @Test
    void theCreditLineAskedForAndPersonalityRightsAreKept() {
        // ADR-0077: Commons' Attribution and Restrictions fields, as extmetadata gives them
        String json = answer("image/jpeg", THUMB, "CC BY-SA 3.0", "Jane", "")
                .replace("\"LicenseShortName\"",
                        "\"Attribution\":{\"value\":\"Photo: <i>Jane Doe</i> / Studio X\"},"
                        + "\"Restrictions\":{\"value\":\"personality|trademarked\"},\"LicenseShortName\"");
        Photo credit = parse(json).orElseThrow().credit();
        assertEquals("Photo: Jane Doe / Studio X", credit.attribution());
        assertTrue(credit.personalityRights());

        Photo plain = parse(answer("image/jpeg", THUMB, "CC0", "Jane", "")).orElseThrow().credit();
        assertNull(plain.attribution());
        assertFalse(plain.personalityRights());
    }

    @Test
    void unusableFilesAreSkipped() {
        assertEquals(Optional.empty(), parse("{\"query\":{\"pages\":[{\"ns\":6,\"title\":\"File:X.jpg\",\"missing\":true}]}}"));
        assertEquals(Optional.empty(), parse(answer("image/svg+xml", THUMB, "CC0", "A", "")), "not a photo format");
        assertEquals(Optional.empty(), parse(answer("image/jpeg", THUMB, "", "A", "")), "no licence stated");
        assertEquals(Optional.empty(), parse(answer("image/jpeg", "https://evil.example/a.jpg", "CC0", "A", "")));
        assertEquals(Optional.empty(), parse("{}"));
    }

    @Test
    void onlyLicencesTheCreditMeetsAreShown() {
        for (String ok : new String[] {"CC BY-SA 4.0", "CC BY 2.0", "CC BY-SA 3.0 de", "CC0", "Public domain", "PD-US"}) {
            assertTrue(parse(answer("image/jpeg", THUMB, ok, "A", "")).isPresent(), ok);
        }
        for (String no : new String[] {"GFDL", "CC BY-NC 2.0", "CC BY-ND 4.0", "CC BY-NC-SA 3.0", "All rights reserved"}) {
            assertEquals(Optional.empty(), parse(answer("image/jpeg", THUMB, no, "A", "")), no);
        }
    }

    @Test
    void onlyWikimediaImageHostsOverHttpsAreFetched() {
        assertEquals(URI.create(THUMB), CommonsPhotoSource.imageUri(THUMB));
        assertEquals(URI.create("https://upload.wikimedia.org/a.jpg"), CommonsPhotoSource.imageUri("https://upload.wikimedia.org/a.jpg"));
        for (String bad : new String[] {
                "http://upload.wikimedia.org/a.jpg",           // not https
                "https://upload.wikimedia.org.evil.example/a.jpg",
                "https://evil.example/upload.wikimedia.org/a.jpg",
                "https://upload.wikimedia.org:8443/a.jpg",     // another port
                "https://user@upload.wikimedia.org/a.jpg",
                "file:///etc/passwd", "not a url", ""}) {
            assertNull(CommonsPhotoSource.imageUri(bad), bad);
        }
    }

    @Test
    void downloadRefusesOtherHostsWithoutARequest() {
        CommonsPhotoSource source = new CommonsPhotoSource(null, URI.create("https://commons.wikimedia.org/w/api.php"), 400, java.time.Duration.ofSeconds(1));
        assertThrows(PhotoSource.UnavailableException.class, () -> source.download(URI.create("https://evil.example/a.jpg")));
    }

    @Test
    void plainTextDecodesAndCollapses() {
        assertEquals("Ünïcode — dash", CommonsPhotoSource.plainText("&#220;n&#xEF;code&nbsp;&#8212;\n dash"));
        assertEquals("<script> as text", CommonsPhotoSource.plainText("&lt;script&gt; as text"));
        assertEquals("", CommonsPhotoSource.plainText("<span></span> "));
        assertEquals("Line one line two", CommonsPhotoSource.plainText("Line one<br/>line two"));
        assertEquals("bad code", CommonsPhotoSource.plainText("bad&#0;code"));
    }

    @Test
    void hiddenTextIsLeftOut() {
        // Commons' {{Unknown|author}}, as it comes from extmetadata (File:Cliftonwebb.jpg).
        assertEquals("Unknown author",
                CommonsPhotoSource.plainText("Unknown author<span style=\"display: none;\">Unknown author</span>"));
        assertEquals("Jane Doe",
                CommonsPhotoSource.plainText("<a href=\"x\">Jane Doe</a><div class='h' style='DISPLAY:NONE'>id <b>42</b></div>"));
        // Only hidden elements go: other styles keep their text.
        assertEquals("Jane Doe", CommonsPhotoSource.plainText("<span style=\"color: red\">Jane Doe</span>"));
    }
}
