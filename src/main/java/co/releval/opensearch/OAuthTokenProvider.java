/* SPDX-License-Identifier: Apache-2.0 */
package co.releval.opensearch;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Obtains App Client access tokens with the OAuth 2.0 client credentials grant, and caches one per node.
 *
 * <p>A token is renewed shortly before it expires, and once more if Releval rejects it. After a failed token
 * request, further requests wait for a short cooldown so an outage does not cause a flood of attempts.
 */
final class OAuthTokenProvider {
    record Credentials(String clientId, String clientSecret) {
        @Override
        public String toString() {
            return "Credentials[clientId=" + clientId + "]";
        }
    }

    /** A Releval API call made with a bearer token. */
    @FunctionalInterface
    interface AuthenticatedCall {
        /** Returns {@code false} if Releval rejected the token. */
        boolean call(String bearerToken) throws IOException;
    }

    private static final Duration FAILURE_COOLDOWN = Duration.ofSeconds(1);
    private static final Duration MAX_RENEWAL_LEAD = Duration.ofSeconds(30);

    private record Token(String value, Instant renewAt) {}

    private final URI endpoint;
    private final Credentials credentials;
    private final RelevalHttp http;
    private final Clock clock;
    private @Nullable Token token;
    private Instant nextAttempt = Instant.MIN;

    OAuthTokenProvider(URI baseUri, Credentials credentials, RelevalHttp http) {
        this(baseUri, credentials, http, Clock.systemUTC());
    }

    OAuthTokenProvider(URI baseUri, Credentials credentials, RelevalHttp http, Clock clock) {
        this.endpoint = baseUri.resolve("oauth2/token");
        this.credentials = credentials;
        this.http = http;
        this.clock = clock;
    }

    /** Makes the call with the cached token, renewing the token and calling once more if Releval rejects it. */
    void call(AuthenticatedCall call) throws IOException {
        var used = token();
        if (call.call(used.value())) {
            return;
        }
        invalidate(used);
        if (!call.call(token().value())) {
            throw new IOException("Releval rejected a newly issued access token");
        }
    }

    private synchronized void invalidate(Token rejected) {
        if (rejected.equals(token)) {
            token = null;
        }
    }

    private synchronized Token token() throws IOException {
        var now = clock.instant();
        var cached = token;
        if (cached != null && now.isBefore(cached.renewAt())) {
            return cached;
        }
        if (now.isBefore(nextAttempt)) {
            throw new IOException("Releval authentication failed recently; waiting before trying again");
        }
        nextAttempt = now.plus(FAILURE_COOLDOWN);
        var issued = requestToken(now);
        token = issued;
        nextAttempt = Instant.MIN;
        return issued;
    }

    private Token requestToken(Instant now) throws IOException {
        var form = "grant_type=client_credentials&client_id=" + encode(credentials.clientId()) + "&client_secret="
                + encode(credentials.clientSecret());
        var response = http.send(
                http.post(endpoint, "application/x-www-form-urlencoded", HttpRequest.BodyPublishers.ofString(form))
                        .build());
        if (response.status() != 200) {
            throw new IOException("Releval's token endpoint returned HTTP " + response.status());
        }
        Map<String, Object> body;
        try {
            body = Json.parse(response.body());
        } catch (IOException | RuntimeException e) {
            throw new IOException("Releval's token endpoint returned invalid JSON");
        }
        if (!(body.get("access_token") instanceof String value)
                || value.isBlank()
                || !(body.get("expires_in") instanceof Number expiresIn)
                || expiresIn.longValue() < 1
                || !"Bearer".equalsIgnoreCase(String.valueOf(body.get("token_type")))) {
            throw new IOException("Releval's token endpoint returned an unusable token");
        }
        // Renew a tenth of the lifetime early, but no more than 30 seconds early.
        var lifetime = Duration.ofSeconds(expiresIn.longValue());
        var tenth = lifetime.dividedBy(10);
        var lead = tenth.compareTo(MAX_RENEWAL_LEAD) < 0 ? tenth : MAX_RENEWAL_LEAD;
        return new Token(value, now.plus(lifetime).minus(lead));
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
