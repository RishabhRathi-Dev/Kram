package io.kram.server.http;

import com.nimbusds.jose.jwk.JWKSet;
import io.kram.engine.port.in.RuntimeOperations;
import io.kram.engine.port.in.WorkflowOperations;
import io.kram.security.JwtAuthenticator;
import org.junit.jupiter.api.Test;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.Base64;
import java.util.Set;
import java.util.regex.Pattern;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class ConsoleAssetsTest {
    @Test void policyAllowsOnlyTheBuiltLoaderAndWasmCompilation() throws Exception {
        String script = "\nimport init from '/console/app.js';\ninit();\n";
        String hash = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(script.getBytes(StandardCharsets.UTF_8)));
        String policy = ConsoleAssets.contentSecurityPolicy("<script type=\"module\">" + script + "</script>");
        String scriptPolicy = policy.substring(policy.indexOf("script-src"), policy.indexOf("; style-src"));
        assertEquals("script-src 'self' 'wasm-unsafe-eval' 'sha256-" + hash + "'", scriptPolicy);
        assertFalse(scriptPolicy.contains("'unsafe-inline'"));
        assertFalse(scriptPolicy.contains("'unsafe-eval'"));
        assertTrue(policy.contains("connect-src 'self'"));
        assertTrue(policy.contains("frame-ancestors 'none'"));
        assertEquals(policy, ConsoleAssets.contentSecurityPolicy("<script>" + script.replace("\n", "\r\n") + "</script>"));
    }

    @Test void consoleRoutesCannotExposeClasspathOrBypassApiAuthentication() throws Exception {
        try (var server = server(); var client = HttpClient.newHttpClient()) {
            server.start();
            var base = URI.create("http://127.0.0.1:" + server.port());
            var redirect = request(client, base, "GET", "/console");
            assertEquals(302, redirect.statusCode());
            assertEquals("/console/", redirect.headers().firstValue("Location").orElseThrow());
            for (String path : Set.of("/console/missing.js", "/console/../openapi.yaml", "/console/%2e%2e/openapi.yaml",
                    "/console/%2e%2e%2fopenapi.yaml", "/console/..%5copenapi.yaml", "/console/io/kram/server/KramServerMain.class",
                    "/console/index.html/anything", "/console/app.js.map")) {
                assertEquals(404, request(client, base, "GET", path).statusCode(), path);
            }
            assertEquals(405, request(client, base, "POST", "/console/").statusCode());
            assertEquals(401, request(client, base, "GET", "/workflows").statusCode());
            assertEquals(401, request(client, base, "POST", "/definitions").statusCode());
        }
    }

    @Test void packagedConsoleServesItsRealLoaderAndWasmWithProductionPolicy() throws Exception {
        boolean built = getClass().getResource("/console/index.html") != null;
        if (Boolean.getBoolean("kram.console.required")) assertTrue(built, "The console profile must package Trunk assets");
        assumeTrue(built, "Build with -Pconsole to check the generated production assets");
        try (var server = server(); var client = HttpClient.newHttpClient()) {
            server.start();
            var base = URI.create("http://127.0.0.1:" + server.port());
            var page = request(client, base, "GET", "/console/");
            assertEquals(200, page.statusCode());
            assertEquals("text/html; charset=utf-8", page.headers().firstValue("Content-Type").orElseThrow());
            assertEquals(ConsoleAssets.contentSecurityPolicy(page.body()), page.headers().firstValue("Content-Security-Policy").orElseThrow());
            assertEquals("nosniff", page.headers().firstValue("X-Content-Type-Options").orElseThrow());
            var assets = Pattern.compile("/console/[A-Za-z0-9_.-]+\\.(?:js|css|wasm)").matcher(page.body());
            var seen = new java.util.HashSet<String>();
            while (assets.find()) {
                String path = assets.group();
                if (!seen.add(path)) continue;
                var asset = request(client, base, "GET", path);
                assertEquals(200, asset.statusCode(), path);
                if (path.endsWith(".wasm")) assertEquals("application/wasm", asset.headers().firstValue("Content-Type").orElseThrow());
                var head = request(client, base, "HEAD", path);
                assertEquals(200, head.statusCode(), path);
                assertTrue(head.body().isEmpty());
                assertTrue(Long.parseLong(head.headers().firstValue("Content-Length").orElseThrow()) > 0);
            }
            assertTrue(seen.stream().anyMatch(p -> p.endsWith(".js")), "Trunk JavaScript must be packaged");
            assertTrue(seen.stream().anyMatch(p -> p.endsWith(".wasm")), "Trunk Wasm must be packaged");
        }
    }

    private static KramHttpServer server() throws Exception {
        var clock = Clock.systemUTC();
        return new KramHttpServer(new InetSocketAddress("127.0.0.1", 0), null, false,
                new JwtAuthenticator(JWKSet::new, Set::of, "test", "kram", clock),
                unusedPort(WorkflowOperations.class), unusedPort(RuntimeOperations.class), null, clock);
    }
    private static <T> T unusedPort(Class<T> type) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, args) -> {
            throw new AssertionError("Static assets must not call engine ports: " + method);
        }));
    }
    private static HttpResponse<String> request(HttpClient client, URI base, String method, String path) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(base + path)).method(method, HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
