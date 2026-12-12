package io.kram.security;

import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.net.*;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.*;
import static org.junit.jupiter.api.Assertions.*;

class RemoteJwksIT {
    @TempDir Path temporary;

    @Test void httpsCacheCoalescesMissesRotatesKeysAndBoundsRevocationAndOutageWindow() throws Exception {
        var first = new RSAKeyGenerator(2048).keyID("first").generate();
        var second = new RSAKeyGenerator(2048).keyID("second").generate();
        try (var idp = new FakeIdp(temporary); var keys = new RemoteJwks(idp.uri, idp.clock, idp.client())) {
            idp.body.set(new JWKSet(first.toPublicJWK()).toString());
            assertEquals(first.toPublicJWK(), keys.key("first"));
            assertEquals(first.toPublicJWK(), keys.key("first"));
            assertNull(keys.key("unknown")); assertEquals(1, idp.requests.get());
            idp.clock.advance(31);
            idp.body.set(new JWKSet(second.toPublicJWK()).toString());
            assertEquals(second.toPublicJWK(), keys.key("second"));
            assertNull(keys.key("first"));
            for (int index = 0; index < 20; index++) assertNull(keys.key("missing-" + index));
            assertEquals(2, idp.requests.get());
            idp.status.set(503); idp.clock.advance(31);
            assertNull(keys.key("not-yet-rotated"));
            assertEquals(second.toPublicJWK(), keys.key("second"), "Fresh cached keys survive a brief IdP outage");
            idp.clock.advance(301);
            assertThrows(AuthenticationException.class, () -> keys.key("second"), "Expired keys must not outlive a revocation indefinitely");
            int attempts = idp.requests.get();
            assertThrows(AuthenticationException.class, () -> keys.key("second"));
            assertEquals(attempts, idp.requests.get(), "Failed refreshes are rate limited");
            idp.status.set(200); idp.clock.advance(31);
            idp.body.set(new JWKSet(first.toPublicJWK()).toString());
            assertEquals(first.toPublicJWK(), keys.key("first"));
            assertNull(keys.key("second"));
        }
    }

    @Test void rejectsRedirectsOversizedDocumentsPrivateKeysAndInsecureTransport() throws Exception {
        try (var idp = new FakeIdp(temporary)) {
            assertThrows(IllegalArgumentException.class, () -> new RemoteJwks(URI.create("http://localhost/jwks"), idp.clock, idp.client()));
            for (String response : new String[]{"redirect", " ".repeat(300_000), "{", new JWKSet(new RSAKeyGenerator(2048).keyID("secret").generate()).toString(false)}) {
                idp.status.set(response.equals("redirect") ? 302 : 200); idp.body.set(response);
                int before = idp.requests.get();
                try (var keys = new RemoteJwks(idp.uri, idp.clock, idp.client())) {
                    assertThrows(AuthenticationException.class, () -> keys.key("secret"));
                    assertEquals(before + 1, idp.requests.get(), "Redirects must not be followed");
                }
            }
        }
    }

    static final class MutableClock extends Clock {
        private Instant now = Instant.now();
        void advance(long seconds) { now = now.plusSeconds(seconds); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }

    private static final class FakeIdp implements AutoCloseable {
        final HttpsServer server;
        final URI uri;
        final MutableClock clock = new MutableClock();
        final AtomicReference<String> body = new AtomicReference<>("{}");
        final AtomicInteger status = new AtomicInteger(200), requests = new AtomicInteger();
        final Path store;
        final char[] password = "integration-test-only".toCharArray();

        FakeIdp(Path directory) throws Exception {
            store = directory.resolve("idp-" + java.util.UUID.randomUUID() + ".p12");
            String executable = System.getProperty("os.name").startsWith("Windows") ? "keytool.exe" : "keytool";
            var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", executable).toString(), "-genkeypair", "-alias", "idp",
                    "-keyalg", "RSA", "-keysize", "2048", "-dname", "CN=localhost", "-ext", "SAN=dns:localhost,ip:127.0.0.1", "-storetype", "PKCS12",
                    "-keystore", store.toString(), "-storepass", new String(password), "-validity", "2", "-noprompt").redirectErrorStream(true).start();
            try {
                assertTrue(process.waitFor(30, TimeUnit.SECONDS), "Test IdP certificate generation timed out");
                assertEquals(0, process.exitValue(), new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
            } finally { if (process.isAlive()) process.destroyForcibly(); }
            server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
            server.setHttpsConfigurator(new HttpsConfigurator(TlsContexts.load(store, password, null, null)));
            server.createContext("/", exchange -> {
                requests.incrementAndGet(); byte[] bytes = body.get().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.getResponseHeaders().set("Location", "/redirected");
                try { exchange.sendResponseHeaders(status.get(), bytes.length); exchange.getResponseBody().write(bytes); }
                catch (java.io.IOException closedByBoundedReader) { }
                finally { exchange.close(); }
            });
            server.start(); uri = URI.create("https://localhost:" + server.getAddress().getPort() + "/.well-known/jwks.json");
        }
        HttpClient client() { return HttpClient.newBuilder().sslContext(TlsContexts.load(null, null, store, password)).followRedirects(HttpClient.Redirect.NEVER).build(); }
        @Override public void close() { server.stop(0); }
    }
}
