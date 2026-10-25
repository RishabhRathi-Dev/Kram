package io.kram.security;

import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.*;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.*;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;

/** Local development key/token provisioning. Production tokens should come from an identity provider. */
public final class IdentityTool {
    private IdentityTool() { }
    public static void main(String[] args) throws Exception {
        switch (args[0]) {
            case "generate" -> {
                var directory = Path.of(args[1]); Files.createDirectories(directory);
                var key = new RSAKeyGenerator(3072).keyID(UUID.randomUUID().toString()).generate();
                Files.writeString(directory.resolve("jwt-private.jwk"), key.toJSONString(), StandardOpenOption.CREATE_NEW);
                Files.writeString(directory.resolve("jwks.json"), new JWKSet(key.toPublicJWK()).toString(), StandardOpenOption.CREATE_NEW);
            }
            case "token" -> {
                var key = RSAKey.parse(Files.readString(Path.of(args[1]))); var now = Instant.now();
                long seconds = Long.parseLong(args[5]); if (seconds < 1 || seconds > 86400) throw new IllegalArgumentException("Token lifetime must be 1..86400 seconds");
                var claims = new JWTClaimsSet.Builder().issuer(args.length > 6 ? args[6] : "kram-dev").audience(args.length > 7 ? args[7] : "kram")
                        .subject(args[2]).claim("actor_kind", args[3]).claim("scope", args[4]).jwtID(UUID.randomUUID().toString())
                        .issueTime(Date.from(now)).expirationTime(Date.from(now.plusSeconds(seconds))).build();
                var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).type(JOSEObjectType.JWT).build(), claims);
                jwt.sign(new RSASSASigner(key)); System.out.println(jwt.serialize());
            }
            case "revoke" -> {
                var token = SignedJWT.parse(Files.readString(Path.of(args[1])).strip());
                Files.writeString(Path.of(args[2]), token.getJWTClaimsSet().getJWTID() + System.lineSeparator(), StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            }
            default -> throw new IllegalArgumentException("Use generate <directory>, token <private-jwk> <subject> <kind> <scopes> <seconds> [issuer audience], or revoke <token-file> <revocations-file>");
        }
    }
}
