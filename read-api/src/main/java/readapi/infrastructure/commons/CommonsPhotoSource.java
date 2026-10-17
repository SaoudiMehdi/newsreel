package readapi.infrastructure.commons;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import readapi.domain.model.Photo;
import readapi.domain.model.PhotoImage;
import readapi.domain.port.PhotoSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@link PhotoSource} on the Wikimedia Commons API (ADR-0065). A lookup asks for the file's
 * thumbnail URL, media type and licence metadata; a download fetches that thumbnail. Only
 * Wikimedia's own HTTPS image hosts are fetched, without following redirects, and only
 * images of at most {@link #MAX_BYTES}.
 */
@Component
@Profile("!dev")
class CommonsPhotoSource implements PhotoSource {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);
    /**
     * Everything a request may take, headers and body together (ADR-0067). The client's own
     * request timeout covers only the wait for the headers: a body that stalls after them would
     * otherwise hold its concurrency slot forever.
     */
    static final Duration DEADLINE = Duration.ofSeconds(8);
    /** How long a request waits for a free slot before answering "busy": bursts queue briefly. */
    static final Duration SLOT_WAIT = Duration.ofSeconds(2);
    /** Wikimedia asks for a descriptive User-Agent (its User-Agent policy). */
    static final String USER_AGENT =
            "Newsreel read-api (+https://github.com/SaoudiMehdi/newsreel)";
    /** Requests to Commons at once: the caches absorb repeats, so few are ever needed. */
    static final int MAX_CONCURRENT = 4;
    static final int MAX_BYTES = 2 * 1024 * 1024;
    static final Set<String> IMAGE_TYPES = Set.of("image/jpeg", "image/png", "image/webp");
    static final Set<String> IMAGE_HOSTS = Set.of("upload.wikimedia.org", "thumb.wikimedia.org");
    /** CC0, public domain, or CC BY / CC BY-SA of any version and port (the council review, 2026-10-17). */
    static final java.util.regex.Pattern ALLOWED_LICENCE = java.util.regex.Pattern.compile(
            "(?i)(CC0.*|public domain.*|PD(-.*)?|PDM.*|CC[ -]BY(-SA)?[ -]\\d(\\.\\d)?.*)");
    private static final int MAX_AUTHOR = 200;

    private final HttpClient http;
    private final URI api;
    private final int width;
    private final Duration deadline;
    private final Semaphore requests = new Semaphore(MAX_CONCURRENT);

    @Autowired
    CommonsPhotoSource(@Value("${photos.commons-api}") String api, @Value("${photos.width}") int width) {
        this(HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).followRedirects(HttpClient.Redirect.NEVER).build(),
                URI.create(api), width, DEADLINE);
    }

    /** Tests pass a short deadline. */
    CommonsPhotoSource(HttpClient http, URI api, int width, Duration deadline) {
        this.http = http;
        this.api = api;
        this.width = width;
        this.deadline = deadline;
    }

    @Override
    public Optional<Found> lookup(String commonsFile) {
        String query = "?action=query&format=json&formatversion=2&prop=imageinfo"
                + "&iiprop=url%7Cmime%7Cextmetadata"
                + "&iiextmetadatafilter=LicenseShortName%7CLicenseUrl%7CArtist%7CAttribution%7CRestrictions"
                + "&iiurlwidth=" + width
                + "&titles=" + URLEncoder.encode("File:" + commonsFile, StandardCharsets.UTF_8);
        return fetch(URI.create(api + query), (status, type, body) -> {
            if (status != 200) throw new UnavailableException("Commons answered " + status, null);
            return parse(JSON.readTree(body));
        });
    }

    /** The file's thumbnail and credit, from an imageinfo answer; empty if it isn't usable. */
    static Optional<Found> parse(JsonNode root) {
        JsonNode page = root.path("query").path("pages").path(0);
        if (page.isMissingNode() || page.has("missing")) return Optional.empty();
        JsonNode info = page.path("imageinfo").path(0);
        if (!IMAGE_TYPES.contains(info.path("mime").asString(""))) return Optional.empty();
        URI thumbnail = imageUri(info.path("thumburl").asString(""));
        JsonNode meta = info.path("extmetadata");
        String licence = plainText(meta.path("LicenseShortName").path("value").asString(""));
        String source = info.path("descriptionurl").asString("");
        if (thumbnail == null || licence.isEmpty() || !source.startsWith("https://commons.wikimedia.org/")) {
            return Optional.empty();
        }
        // Only licences whose terms the site's credit meets: anything else (GFDL alone, NC, ND,
        // an unknown name) shows initials instead
        if (!ALLOWED_LICENCE.matcher(licence).matches()) return Optional.empty();
        String licenceUrl = meta.path("LicenseUrl").path("value").asString("");
        String author = plainText(meta.path("Artist").path("value").asString(""));
        if (author.length() > MAX_AUTHOR) author = author.substring(0, MAX_AUTHOR - 1) + "…";
        // ADR-0077: the credit line the file asks for, and Commons' personality rights warning
        // ({{Personality rights}} puts "personality" in Restrictions, a "|"-separated list)
        String attribution = plainText(meta.path("Attribution").path("value").asString(""));
        if (attribution.length() > MAX_AUTHOR) attribution = attribution.substring(0, MAX_AUTHOR - 1) + "…";
        boolean personality = java.util.Arrays.asList(
                meta.path("Restrictions").path("value").asString("").split("\\|")).contains("personality");
        return Optional.of(new Found(new Photo(
                author.isEmpty() ? null : author,
                licence,
                licenceUrl.startsWith("https://") || licenceUrl.startsWith("http://") ? licenceUrl : null,
                source,
                attribution.isEmpty() ? null : attribution,
                personality), thumbnail));
    }

    /** An https URI on a Wikimedia image host, on the default port, or null. */
    static URI imageUri(String url) {
        try {
            URI uri = URI.create(url);
            return "https".equals(uri.getScheme()) && IMAGE_HOSTS.contains(uri.getHost()) && uri.getPort() == -1
                    && uri.getUserInfo() == null ? uri : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    @Override
    public PhotoImage download(URI thumbnail) {
        if (imageUri(thumbnail.toString()) == null) {
            throw new UnavailableException("Not a Wikimedia image URL: " + thumbnail, null);
        }
        return fetch(thumbnail, (status, type, body) -> {
            if (status != 200 || !IMAGE_TYPES.contains(type)) {
                throw new UnavailableException("Commons answered " + status + " " + type, null);
            }
            return new PhotoImage(body, type);
        });
    }

    /** What to make of a response: its status, media type (lower case, no parameters) and body. */
    @FunctionalInterface
    interface Reader<T> {
        T read(int status, String type, byte[] body) throws IOException;
    }

    /**
     * One GET, within the concurrency cap, finished (headers and body, at most
     * {@link #MAX_BYTES}) within the deadline or abandoned: its slot is always given back.
     */
    <T> T fetch(URI uri, Reader<T> reader) {
        try {
            if (!requests.tryAcquire(SLOT_WAIT.toMillis(), TimeUnit.MILLISECONDS)) {
                throw new BusyException(MAX_CONCURRENT + " requests to Commons already running");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new UnavailableException("Interrupted", e);
        }
        CompletableFuture<HttpResponse<byte[]>> exchange = null;
        try {
            HttpRequest request = HttpRequest.newBuilder(uri).timeout(deadline).header("User-Agent", USER_AGENT).GET().build();
            exchange = http.sendAsync(request, info -> new LimitedBody(MAX_BYTES));
            HttpResponse<byte[]> response = exchange.get(deadline.toMillis(), TimeUnit.MILLISECONDS);
            String type = response.headers().firstValue("Content-Type").orElse("")
                    .split(";")[0].trim().toLowerCase(Locale.ROOT);
            return reader.read(response.statusCode(), type, response.body());
        } catch (TimeoutException e) {
            exchange.cancel(true);   // aborts the exchange: the connection is closed, not left reading
            throw new UnavailableException("No complete answer from " + uri.getHost() + " within " + deadline.toSeconds() + " s", e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof UnavailableException u) throw u;
            throw new UnavailableException("Couldn't read " + uri.getHost() + ": " + e.getCause(), e.getCause());
        } catch (UnavailableException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            throw new UnavailableException("Couldn't read " + uri.getHost() + ": " + e.getMessage(), e);
        } catch (InterruptedException e) {
            if (exchange != null) exchange.cancel(true);
            Thread.currentThread().interrupt();
            throw new UnavailableException("Interrupted", e);
        } finally {
            requests.release();
        }
    }

    /** A body read into memory, abandoned (and the exchange cancelled) beyond {@code max} bytes. */
    static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final int max;
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private final java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        private Flow.Subscription subscription;

        LimitedBody(int max) {
            this.max = max;
        }

        @Override
        public CompletionStage<byte[]> getBody() {
            return result;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            if (result.isDone()) return;
            for (ByteBuffer buffer : buffers) {
                if (bytes.size() + buffer.remaining() > max) {
                    subscription.cancel();
                    result.completeExceptionally(new UnavailableException("Larger than " + max + " bytes", null));
                    return;
                }
                byte[] chunk = new byte[buffer.remaining()];
                buffer.get(chunk);
                bytes.write(chunk, 0, chunk.length);
            }
        }

        @Override
        public void onError(Throwable error) {
            result.completeExceptionally(error);
        }

        @Override
        public void onComplete() {
            result.complete(bytes.toByteArray());
        }
    }

    /** Tags that separate words (line breaks, blocks) become a space; others just go. */
    private static final Pattern BREAK_TAG = Pattern.compile("(?i)</?(br|p|div|li|ul|ol|tr|td|th|table)\\b[^>]*>");
    private static final Pattern TAG = Pattern.compile("<[^>]*>");
    /**
     * An element hidden with display:none, content included. Commons' {{Unknown|author}} gives
     * "Unknown author&lt;span style="display: none;"&gt;Unknown author&lt;/span&gt;": kept, its text
     * read "Unknown authorUnknown author".
     */
    private static final Pattern HIDDEN = Pattern.compile(
            "(?is)<(\\w+)\\b[^>]*\\bstyle\\s*=\\s*([\"'])[^\"']*display\\s*:\\s*none[^\"']*\\2[^>]*>.*?</\\1\\s*>");
    private static final Pattern NUMERIC_ENTITY = Pattern.compile("&#(x?)([0-9a-fA-F]{1,6});");

    /**
     * Commons' metadata is HTML (an author is often a link): its text only, entities decoded,
     * spaces collapsed, and what a browser wouldn't show left out. The front end must still
     * treat it as text, never markup.
     */
    static String plainText(String html) {
        String visible = HIDDEN.matcher(html).replaceAll("");
        String text = TAG.matcher(BREAK_TAG.matcher(visible).replaceAll(" ")).replaceAll("");
        Matcher m = NUMERIC_ENTITY.matcher(text);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            int code;
            try {
                code = Integer.parseInt(m.group(2), m.group(1).isEmpty() ? 10 : 16);
            } catch (NumberFormatException e) {
                code = -1;
            }
            m.appendReplacement(out, Character.isValidCodePoint(code) && code > 31
                    ? Matcher.quoteReplacement(Character.toString(code)) : " ");
        }
        m.appendTail(out);
        return out.toString()
                .replace("&nbsp;", " ").replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&amp;", "&")
                .replaceAll("\\s+", " ").trim();
    }
}
