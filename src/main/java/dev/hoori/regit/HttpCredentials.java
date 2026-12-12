package dev.hoori.regit;

import java.io.IOException;
import java.net.URI;
import java.util.Base64;
import java.util.Objects;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Supplies an Authorization header for each HTTP request. Use a provider scoped to the expected host. */
@FunctionalInterface
public interface HttpCredentials {
    String authorization(URI endpoint) throws IOException;

    static HttpCredentials basic(String user, String password) {
        if (user.contains(":")) throw new IllegalArgumentException("Invalid Basic username");
        String encoded = Base64.getEncoder().encodeToString((user + ":" + Objects.requireNonNull(password)).getBytes(UTF_8));
        return endpoint -> "Basic " + encoded;
    }

    static HttpCredentials bearer(String token) {
        if (token.isBlank() || token.chars().anyMatch(c -> c < 33 || c > 126))
            throw new IllegalArgumentException("Invalid bearer token");
        return endpoint -> "Bearer " + token;
    }
}
