package io.kram.security;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.SignedJWT;
import io.kram.engine.domain.Actor;
import java.time.Clock;
import java.util.*;
import java.util.function.Supplier;

/** Fixed-algorithm access-token verification. Key and revocation suppliers support live rotation. */
public final class JwtAuthenticator {
    private final Supplier<JWKSet> keys; private final Supplier<Set<String>> revoked;
    private final String issuer; private final String audience; private final Clock clock;
    public JwtAuthenticator(Supplier<JWKSet> keys, Supplier<Set<String>> revoked, String issuer, String audience, Clock clock) {
        this.keys = keys; this.revoked = revoked; this.issuer = Objects.requireNonNull(issuer); this.audience = Objects.requireNonNull(audience); this.clock = clock;
    }
    public AuthenticatedActor authenticate(String authorization) {
        if (authorization == null || !authorization.startsWith("Bearer ") || authorization.length() > 16384) throw new AuthenticationException("Bearer token required");
        try {
            var token = SignedJWT.parse(authorization.substring(7));
            if (!JWSAlgorithm.RS256.equals(token.getHeader().getAlgorithm()) || token.getHeader().getCriticalParams() != null) throw new AuthenticationException("Unsupported token algorithm or critical header");
            var key = keys.get().getKeyByKeyId(token.getHeader().getKeyID());
            if (!(key instanceof RSAKey rsa) || rsa.getKeyUse() != null && !com.nimbusds.jose.jwk.KeyUse.SIGNATURE.equals(rsa.getKeyUse())
                    || rsa.getAlgorithm() != null && !JWSAlgorithm.RS256.equals(rsa.getAlgorithm()) || rsa.toRSAPublicKey().getModulus().bitLength() < 2048
                    || !token.verify(new RSASSAVerifier(rsa.toRSAPublicKey()))) throw new AuthenticationException("Invalid token signature");
            var claims = token.getJWTClaimsSet(); var now = clock.instant();
            if (!issuer.equals(claims.getIssuer()) || !claims.getAudience().contains(audience)
                    || claims.getExpirationTime() == null || !now.isBefore(claims.getExpirationTime().toInstant())
                    || claims.getNotBeforeTime() != null && now.isBefore(claims.getNotBeforeTime().toInstant())
                    || claims.getIssueTime() == null || claims.getIssueTime().toInstant().isAfter(now.plusSeconds(30))
                    || claims.getSubject() == null || claims.getSubject().isBlank()
                    || claims.getJWTID() == null || revoked.get().contains(claims.getJWTID())) throw new AuthenticationException("Invalid, expired or revoked token claims");
            var scope = claims.getStringClaim("scope");
            var scopes = scope == null || scope.isBlank() ? Set.<String>of() : Set.copyOf(Arrays.asList(scope.strip().split("\\s+")));
            var kind = claims.getStringClaim("actor_kind");
            if (kind == null) kind = "human";
            if (!Set.of("human", "service", "worker").contains(kind)) throw new AuthenticationException("Invalid actor kind");
            return new AuthenticatedActor(new Actor(kind, claims.getSubject()), scopes, claims.getJWTID());
        } catch (AuthenticationException failure) { throw failure; }
        catch (Exception failure) { throw new AuthenticationException("Invalid access token", failure); }
    }
}
