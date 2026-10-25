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
