package io.kram.security;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.*;
import java.net.URI;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;

/** Bounded HTTPS JWKS cache. Unknown-key refreshes are coalesced and rate limited. */
public final class RemoteJwks implements AutoCloseable {
    private static final int MAX_BYTES = 256 * 1024;
    private static final Duration LIFETIME = Duration.ofMinutes(5), RETRY = Duration.ofSeconds(30);
    private final URI endpoint;
    private final Clock clock;
    private final HttpClient client;
    private JWKSet cached;
    private Instant expires = Instant.MIN, nextRefresh = Instant.MIN;

    public RemoteJwks(URI endpoint, Clock clock) {
        this(endpoint, clock, HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build());
    }

    public RemoteJwks(URI endpoint, Clock clock, HttpClient client) {
        if (!"https".equals(endpoint.getScheme()) || endpoint.getHost() == null || endpoint.getUserInfo() != null
                || endpoint.getQuery() != null || endpoint.getFragment() != null || client.followRedirects() != HttpClient.Redirect.NEVER) {
            throw new IllegalArgumentException("JWKS requires HTTPS and forbids redirects, credentials, queries and fragments");
        }
        this.endpoint = endpoint; this.clock = Objects.requireNonNull(clock); this.client = Objects.requireNonNull(client);
    }

    public synchronized JWK key(String kid) {
        if (kid == null || kid.isBlank() || kid.length() > 256) throw new AuthenticationException("Signing key ID is required");
        var now = clock.instant();
        var key = cached == null ? null : cached.getKeyByKeyId(kid);
        if (now.isBefore(expires) && key != null) return key;
        if (!now.isBefore(nextRefresh)) {
            nextRefresh = now.plus(RETRY);
            try {
                cached = fetch();
                expires = clock.instant().plus(LIFETIME);
            } catch (Exception failure) {
                // A known key remains usable only during the existing five-minute lifetime.
                // Expired keys fail closed so key revocation has a bounded propagation time.
                if (!clock.instant().isBefore(expires)) throw new AuthenticationException("Signing keys are unavailable", failure);
            }
        }
        if (cached == null || !clock.instant().isBefore(expires)) throw new AuthenticationException("Signing keys are unavailable");
        return cached.getKeyByKeyId(kid);
    }

    private JWKSet fetch() throws Exception {
        var request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(10)).header("Accept", "application/json").GET().build();
        var pending = client.sendAsync(request, ignored -> new LimitedBody());
        HttpResponse<byte[]> response;
        try { response = pending.get(11, TimeUnit.SECONDS); }
        catch (Exception failure) { pending.cancel(true); if (failure instanceof InterruptedException) Thread.currentThread().interrupt(); throw failure; }
        if (response.statusCode() != 200) throw new IllegalStateException("JWKS endpoint did not return success");
        var result = JWKSet.parse(new String(response.body(), StandardCharsets.UTF_8));
        if (result.getKeys().size() > 100) throw new IllegalArgumentException("Too many signing keys");
        var valid = new ArrayList<JWK>(); var identifiers = new HashSet<String>();
        for (var candidate : result.getKeys()) {
            if (candidate.isPrivate()) throw new IllegalArgumentException("JWKS must contain only public keys");
            if (!(candidate instanceof RSAKey rsa) || candidate.getKeyID() == null || candidate.getKeyID().isBlank()
                    || candidate.getKeyUse() != null && !KeyUse.SIGNATURE.equals(candidate.getKeyUse())
                    || candidate.getAlgorithm() != null && !JWSAlgorithm.RS256.equals(candidate.getAlgorithm())
                    || rsa.toRSAPublicKey().getModulus().bitLength() < 2048) continue;
            if (!identifiers.add(candidate.getKeyID())) throw new IllegalArgumentException("Duplicate signing key ID");
            valid.add(candidate);
        }
        if (valid.isEmpty()) throw new IllegalArgumentException("JWKS contains no RS256 verification keys");
        return new JWKSet(valid);
    }

    private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final HttpResponse.BodySubscriber<byte[]> delegate = HttpResponse.BodySubscribers.ofByteArray();
        private Flow.Subscription subscription;
        private long length;
        @Override public CompletionStage<byte[]> getBody() { return delegate.getBody(); }
        @Override public void onSubscribe(Flow.Subscription subscription) { this.subscription = subscription; delegate.onSubscribe(subscription); }
        @Override public void onNext(List<ByteBuffer> chunks) {
            for (var chunk : chunks) length += chunk.remaining();
            if (length > MAX_BYTES) { subscription.cancel(); delegate.onError(new java.io.IOException("JWKS response is too large")); }
            else delegate.onNext(chunks);
        }
        @Override public void onError(Throwable failure) { delegate.onError(failure); }
        @Override public void onComplete() { delegate.onComplete(); }
    }

    @Override public void close() { client.close(); }
}
