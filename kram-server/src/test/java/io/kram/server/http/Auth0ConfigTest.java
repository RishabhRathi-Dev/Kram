package io.kram.server.http;

import com.nimbusds.jose.jwk.JWKSet;
import io.kram.security.JwtAuthenticator;
import io.kram.server.configuration.Auth0Config;
import io.kram.server.json.JsonCodec;
import org.junit.jupiter.api.Test;
import java.net.*;
import java.net.http.*;
import java.time.Clock;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class Auth0ConfigTest {
    @Test void validatesTenantAndConfinesEveryEndpointAndCspToItsHttpsOrigin() {
        var config = configuration();
        assertEquals("https://login.example.com/", config.issuer());
        assertEquals("https://login.example.com/oauth/token", config.tokenEndpoint());
        assertEquals("https://login.example.com/.well-known/jwks.json", config.jwksUri().toString());
        assertTrue(ConsoleAssets.contentSecurityPolicy("", config).contains("connect-src 'self' https://login.example.com;"));
        for (String domain : List.of("http://login.example.com", "https://login.example.com/evil", "https://user@login.example.com", "https://login.example.com?x=1", "https://login.example.com#fragment", "https://login.example.com:8443")) {
            assertThrows(IllegalArgumentException.class, () -> Auth0Config.from(Map.of("KRAM_AUTH0_DOMAIN", domain, "KRAM_AUTH0_CLIENT_ID", "spa", "KRAM_AUTH0_AUDIENCE", "api")));
        }
        assertThrows(IllegalArgumentException.class, () -> Auth0Config.from(Map.of("KRAM_AUTH0_CLIENT_ID", "spa")));
        assertThrows(IllegalArgumentException.class, () -> Auth0Config.from(Map.of("KRAM_AUTH0_DOMAIN", "login.example.com", "KRAM_AUTH0_CLIENT_ID", "spa", "KRAM_AUTH0_AUDIENCE", "api", "KRAM_AUTH0_SCOPES", "openid offline_access")));
        assertThrows(IllegalArgumentException.class, () -> new Auth0Config(true, config.issuer(), "spa", "native", "api", config.scopes(), config.authorizationEndpoint(), "https://evil.example/token", config.logoutEndpoint()));
    }

    @Test void publicConfigurationHasNoSecretsAndOtherApiRoutesStillRequireAuthentication() throws Exception {
        var clock = Clock.systemUTC(); var config = configuration();
        var auth = new JwtAuthenticator(JWKSet::new, Set::of, "issuer", "api", clock);
        try (var server = new KramHttpServer(new InetSocketAddress("127.0.0.1", 0), null, false, auth, null, null, null, clock, config);
             var client = HttpClient.newHttpClient()) {
            server.start(); var base = URI.create("http://127.0.0.1:" + server.port());
            var response = client.send(HttpRequest.newBuilder(base.resolve("/console/auth/config")).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode());
            assertEquals(config, new JsonCodec().read(response.body(), Auth0Config.class));
            assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
            assertFalse(response.body().contains("clientSecret"));
            assertEquals(405, client.send(HttpRequest.newBuilder(base.resolve("/console/auth/config")).POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.discarding()).statusCode());
            assertEquals(401, client.send(HttpRequest.newBuilder(base.resolve("/definitions")).GET().build(), HttpResponse.BodyHandlers.discarding()).statusCode());
        }
    }

    private static Auth0Config configuration() {
        return Auth0Config.from(Map.of("KRAM_AUTH0_DOMAIN", "login.example.com", "KRAM_AUTH0_CLIENT_ID", "spa-public", "KRAM_AUTH0_DESKTOP_CLIENT_ID", "native-public", "KRAM_AUTH0_AUDIENCE", "kram-api"));
    }
}
