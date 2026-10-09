package readapi.domain.model;

/** An actor photo's thumbnail: its bytes and their media type (image/jpeg, image/png or image/webp). */
public record PhotoImage(byte[] bytes, String contentType) {}
