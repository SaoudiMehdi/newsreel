package readapi.web;

import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.resource.NoResourceFoundException;
import readapi.domain.port.DeadLetterReader;
import readapi.domain.port.PhotoSource;
import readapi.web.dto.Responses.ErrorResponse;

/**
 * Every error is JSON {@code {"error": "..."}} with its status. The one exception: a browser
 * asking for a page that doesn't exist gets the site's 404 page, not JSON.
 */
@RestControllerAdvice
class ApiErrors {

    private static final Logger log = LoggerFactory.getLogger(ApiErrors.class);

    @ExceptionHandler(ApiException.class)
    ResponseEntity<ErrorResponse> api(ApiException e) {
        return json(e.status).body(new ErrorResponse(e.getMessage()));
    }

    @ExceptionHandler(DeadLetterReader.BusyException.class)
    ResponseEntity<ErrorResponse> deadLettersBusy(DeadLetterReader.BusyException e) {
        return json(HttpStatus.SERVICE_UNAVAILABLE).header("Retry-After", "5")
                .body(new ErrorResponse("Dead letters are being read by other requests; try again in a few seconds"));
    }

    @ExceptionHandler(DeadLetterReader.UnavailableException.class)
    ResponseEntity<ErrorResponse> kafkaUnavailable(DeadLetterReader.UnavailableException e) {
        log.warn("Dead letters unavailable: {}", e.getMessage());
        return json(HttpStatus.SERVICE_UNAVAILABLE)
                .body(new ErrorResponse("Dead letters can't be read right now (Kafka unavailable)"));
    }

    @ExceptionHandler(PhotoSource.BusyException.class)
    ResponseEntity<ErrorResponse> photosBusy(PhotoSource.BusyException e) {
        return json(HttpStatus.SERVICE_UNAVAILABLE).header("Retry-After", "5")
                .body(new ErrorResponse("Photos are busy; try again in a few seconds"));
    }

    @ExceptionHandler(PhotoSource.UnavailableException.class)
    ResponseEntity<ErrorResponse> photosUnavailable(PhotoSource.UnavailableException e) {
        log.warn("Photo unavailable: {}", e.getMessage());
        return json(HttpStatus.SERVICE_UNAVAILABLE).header("Retry-After", "60")
                .body(new ErrorResponse("Photos can't be fetched right now (Wikimedia Commons unavailable)"));
    }

    @ExceptionHandler(NoResourceFoundException.class)
    ResponseEntity<?> notFound(NoResourceFoundException e, HttpServletRequest request) {
        String accept = request.getHeader(HttpHeaders.ACCEPT);
        boolean page = !request.getRequestURI().startsWith("/api/") && accept != null && accept.contains("text/html");
        if (page && NOT_FOUND_PAGE != null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).contentType(MediaType.TEXT_HTML).body(NOT_FOUND_PAGE);
        }
        // JSON set explicitly: a browser that accepts only HTML still gets the error, not an empty 404.
        return ResponseEntity.status(HttpStatus.NOT_FOUND).contentType(MediaType.APPLICATION_JSON)
                .body(new ErrorResponse("No such endpoint: /" + e.getResourcePath()));
    }

    /** static/404.html, read once; null if missing, which falls back to JSON. */
    private static final String NOT_FOUND_PAGE = readPage("static/404.html");

    private static String readPage(String path) {
        try (var in = ApiErrors.class.getClassLoader().getResourceAsStream(path)) {
            return in == null ? null : new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        } catch (java.io.IOException e) {
            return null;
        }
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    ResponseEntity<ErrorResponse> method(HttpRequestMethodNotSupportedException e) {
        return json(HttpStatus.METHOD_NOT_ALLOWED).body(new ErrorResponse("Only GET is supported"));
    }

    /** The client accepts nothing we answer in (e.g. only text/html on an API): not our error. */
    @ExceptionHandler(HttpMediaTypeNotAcceptableException.class)
    ResponseEntity<ErrorResponse> notAcceptable(HttpMediaTypeNotAcceptableException e) {
        return json(HttpStatus.NOT_ACCEPTABLE).body(new ErrorResponse("This endpoint answers in JSON"));
    }

    /**
     * Every error is JSON, set explicitly: Spring would otherwise pick the type from the
     * request's Accept header, and a client accepting only images (a photo request) or only
     * HTML would turn the error itself into a 500 (ADR-0067).
     */
    private static ResponseEntity.BodyBuilder json(HttpStatus status) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON);
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ErrorResponse> unexpected(Exception e) {
        log.error("Request failed", e);
        return json(HttpStatus.INTERNAL_SERVER_ERROR).body(new ErrorResponse("Internal error"));
    }
}
