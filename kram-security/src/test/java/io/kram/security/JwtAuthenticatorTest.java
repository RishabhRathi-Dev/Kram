package io.kram.security;

import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.*;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.*;
import org.junit.jupiter.api.Test;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

class JwtAuthenticatorTest {
    @Test void auth0ProfileExplicitlyAllowsMissingJtiWithStableRevocationIdentity() throws Exception {
        var key = new RSAKeyGenerator(2048).keyID("auth0").generate();
        var now = Instant.now(); var clock = Clock.fixed(now, ZoneOffset.UTC);
        var revoked = new HashSet<String>();
        var claims = new JWTClaimsSet.Builder().issuer("https://tenant.auth0.com/").audience(List.of("kram-api", "https://tenant.auth0.com/userinfo"))
                .subject("auth0|alice").issueTime(Date.from(now)).expirationTime(Date.from(now.plusSeconds(60)))
                .claim("scope", "workflow:read definition:write").build();
        var signed = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("auth0").build(), claims);
        signed.sign(new RSASSASigner(key)); String bearer = "Bearer " + signed.serialize();
        var strict = new JwtAuthenticator(() -> new JWKSet(key.toPublicJWK()), Set::of, "https://tenant.auth0.com/", "kram-api", clock);
        assertThrows(AuthenticationException.class, () -> strict.authenticate(bearer));
        var auth0 = new JwtAuthenticator(kid -> key.toPublicJWK(), () -> Set.copyOf(revoked), "https://tenant.auth0.com/", "kram-api", clock, JwtAuthenticator.TokenProfile.AUTH0);
        var identity = auth0.authenticate(bearer);
        assertEquals("auth0|alice", identity.actor().id());
        assertEquals("human", identity.actor().kind());
        assertTrue(identity.tokenId().matches("sha256:[0-9a-f]{64}"));
        assertEquals(identity.tokenId(), auth0.authenticate(bearer).tokenId());
        identity.require("definition:write");
        assertThrows(AccessDeniedException.class, () -> identity.require("ops:read"));
        revoked.add(identity.tokenId());
        assertThrows(AuthenticationException.class, () -> auth0.authenticate(bearer));
    }

    @Test void auth0MachineTokensAreNotMistakenForHumanActorsAndJtiStillRevokes() throws Exception {
        var key = new RSAKeyGenerator(2048).keyID("auth0").generate();
        var now = Instant.now(); var revoked = new HashSet<String>();
        var auth0 = new JwtAuthenticator(kid -> key.toPublicJWK(), () -> Set.copyOf(revoked), "issuer", "api", Clock.fixed(now, ZoneOffset.UTC), JwtAuthenticator.TokenProfile.AUTH0);
        var claims = new JWTClaimsSet.Builder().issuer("issuer").audience("api").subject("client@clients").jwtID("native-id")
                .issueTime(Date.from(now)).expirationTime(Date.from(now.plusSeconds(60))).claim("gty", "client-credentials").build();
        var token = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("auth0").build(), claims);
        token.sign(new RSASSASigner(key));
        assertEquals("service", auth0.authenticate("Bearer " + token.serialize()).actor().kind());
        assertEquals("native-id", auth0.authenticate("Bearer " + token.serialize()).tokenId());
        revoked.add("native-id");
        assertThrows(AuthenticationException.class, () -> auth0.authenticate("Bearer " + token.serialize()));
    }

    @Test void validatesSignatureClaimsScopesRotationAndRevocation() throws Exception {
        var key = new RSAKeyGenerator(2048).keyID("first").generate();
        var keys = new AtomicReference<>(new JWKSet(key.toPublicJWK())); var revoked = new HashSet<String>();
        var now = Instant.now();
        var auth = new JwtAuthenticator(keys::get, () -> Set.copyOf(revoked), "issuer", "audience", Clock.fixed(now, ZoneOffset.UTC));
        String token = token(key, now, "audience", now.plusSeconds(60));
        var actor = auth.authenticate("Bearer " + token);
        assertEquals("alice", actor.actor().id()); actor.require("workflow:read");
        assertThrows(AccessDeniedException.class, () -> actor.require("workflow:write"));
        assertThrows(AuthenticationException.class, () -> auth.authenticate("Bearer " + token.substring(0, token.length() - 10) + "invalid"));
        assertThrows(AuthenticationException.class, () -> auth.authenticate("Bearer " + token(key, now, "other", now.plusSeconds(60))));
        assertThrows(AuthenticationException.class, () -> auth.authenticate("Bearer " + token(key, now, "audience", now.minusSeconds(1))));
        revoked.add("token-id");
        assertThrows(AuthenticationException.class, () -> auth.authenticate("Bearer " + token));
        revoked.clear(); keys.set(new JWKSet());
        assertThrows(AuthenticationException.class, () -> auth.authenticate("Bearer " + token));
    }
    private static String token(RSAKey key, Instant now, String audience, Instant expires) throws Exception {
        var claims = new JWTClaimsSet.Builder().issuer("issuer").audience(audience).subject("alice").jwtID("token-id")
                .issueTime(Date.from(now)).expirationTime(Date.from(expires)).claim("scope", "workflow:read").build();
        var token = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(), claims); token.sign(new RSASSASigner(key)); return token.serialize();
    }
}
