package readapi.web;

import org.springframework.http.HttpStatus;

/** An error answered as {@code {"error": message}} with this status (see {@link ApiErrors}). */
class ApiException extends RuntimeException {

    final HttpStatus status;

    ApiException(HttpStatus status, String message) {
        super(message);
        this.status = status;
    }
}
