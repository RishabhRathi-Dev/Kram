package io.kram.security;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.SignedJWT;
import io.kram.engine.domain.Actor;
import java.time.Clock;
import java.util.*;
import java.util.function.Supplier;
import java.util.function.Function;

/** Fixed-algorithm access-token verification. Key and revocation suppliers support live rotation. */
public final class JwtAuthenticator {
    public enum TokenProfile { KRAM, AUTH0 }
    private final Function<String, JWK> keys; private final Supplier<Set<String>> revoked;
    private final String issuer; private final String audience; private final Clock clock;
    private final TokenProfile profile;
    public JwtAuthenticator(Supplier<JWKSet> keys, Supplier<Set<String>> revoked, String issuer, String audience, Clock clock) {
        this(kid -> keys.get().getKeyByKeyId(kid), revoked, issuer, audience, clock, TokenProfile.KRAM);
    }
    public JwtAuthenticator(Function<String, JWK> keys, Supplier<Set<String>> revoked, String issuer, String audience, Clock clock, TokenProfile profile) {
        this.keys = Objects.requireNonNull(keys); this.revoked = Objects.requireNonNull(revoked);
        this.issuer = Objects.requireNonNull(issuer); this.audience = Objects.requireNonNull(audience); this.clock = Objects.requireNonNull(clock);
        this.profile = Objects.requireNonNull(profile);
    }
    public AuthenticatedActor authenticate(String authorization) {
        if (authorization == null || !authorization.startsWith("Bearer ") || authorization.length() > 16384) throw new AuthenticationException("Bearer token required");
        try {
            var token = SignedJWT.parse(authorization.substring(7));
            if (!JWSAlgorithm.RS256.equals(token.getHeader().getAlgorithm()) || token.getHeader().getCriticalParams() != null) throw new AuthenticationException("Unsupported token algorithm or critical header");
            var key = keys.apply(token.getHeader().getKeyID());
            if (!(key instanceof RSAKey rsa) || rsa.getKeyUse() != null && !com.nimbusds.jose.jwk.KeyUse.SIGNATURE.equals(rsa.getKeyUse())
                    || rsa.getAlgorithm() != null && !JWSAlgorithm.RS256.equals(rsa.getAlgorithm()) || rsa.toRSAPublicKey().getModulus().bitLength() < 2048
                    || !token.verify(new RSASSAVerifier(rsa.toRSAPublicKey()))) throw new AuthenticationException("Invalid token signature");
            var claims = token.getJWTClaimsSet(); var now = clock.instant();
            String tokenId = claims.getJWTID();
            if (profile == TokenProfile.AUTH0 && tokenId == null) {
                tokenId = "sha256:" + HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                        .digest(authorization.substring(7).getBytes(java.nio.charset.StandardCharsets.US_ASCII)));
            }
            if (!issuer.equals(claims.getIssuer()) || !claims.getAudience().contains(audience)
                    || claims.getExpirationTime() == null || !now.isBefore(claims.getExpirationTime().toInstant())
                    || claims.getNotBeforeTime() != null && now.isBefore(claims.getNotBeforeTime().toInstant())
                    || claims.getIssueTime() == null || claims.getIssueTime().toInstant().isAfter(now.plusSeconds(30))
                    || claims.getSubject() == null || claims.getSubject().isBlank()
                    || tokenId == null || tokenId.isBlank() || revoked.get().contains(tokenId)) throw new AuthenticationException("Invalid, expired or revoked token claims");
            var scope = claims.getStringClaim("scope");
            var scopes = scope == null || scope.isBlank() ? Set.<String>of() : Set.copyOf(Arrays.asList(scope.strip().split("\\s+")));
            var kind = profile == TokenProfile.AUTH0 ? claims.getStringClaim("https://kram.dev/actor_kind") : null;
            if (kind == null) kind = claims.getStringClaim("actor_kind");
            if (kind == null) kind = profile == TokenProfile.AUTH0 && "client-credentials".equals(claims.getStringClaim("gty")) ? "service" : "human";
            if (!Set.of("human", "service", "worker").contains(kind)) throw new AuthenticationException("Invalid actor kind");
            return new AuthenticatedActor(new Actor(kind, claims.getSubject()), scopes, tokenId);
        } catch (AuthenticationException failure) { throw failure; }
        catch (Exception failure) { throw new AuthenticationException("Invalid access token", failure); }
    }
}
