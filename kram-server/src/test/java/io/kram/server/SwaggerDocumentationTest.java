package io.kram.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import com.nimbusds.jose.jwk.JWKSet;
import io.kram.engine.domain.WorkflowDefinition;
import io.kram.engine.port.in.RuntimeOperations;
import io.kram.engine.port.in.WorkflowOperations;
import io.kram.security.JwtAuthenticator;
import io.kram.server.http.KramHttpServer;
import io.kram.server.json.JsonCodec;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class SwaggerDocumentationTest {
    private static final JsonMapper JSON = new JsonMapper();
    private static final YAMLMapper YAML = new YAMLMapper();
    private static final Set<String> HTTP_METHODS = Set.of("get", "post", "put", "delete", "patch", "head", "options", "trace");

    @Test void documentationAndBundledAssetsArePublicButApiAuthenticationIsUnchanged() throws Exception {
        var clock = Clock.systemUTC();
        var authentication = new JwtAuthenticator(JWKSet::new, Set::of, "test", "kram", clock);
        try (var server = new KramHttpServer(new InetSocketAddress("127.0.0.1", 0), null, false, authentication,
                unusedPort(WorkflowOperations.class), unusedPort(RuntimeOperations.class), null, clock);
             var client = HttpClient.newHttpClient()) {
            server.start();
            var base = URI.create("http://127.0.0.1:" + server.port());
            for (String alias : Set.of("/swagger-ui", "/swagger-ui.html")) {
                var redirect = request(client, base, "GET", alias);
                assertEquals(302, redirect.statusCode(), alias);
                assertEquals("/swagger-ui/", redirect.headers().firstValue("Location").orElseThrow());
            }
            for (String page : Set.of("/swagger-ui/", "/swagger-ui/index.html")) {
                var response = request(client, base, "GET", page);
                assertEquals(200, response.statusCode(), page);
                assertTrue(response.headers().firstValue("Content-Type").orElseThrow().startsWith("text/html"));
                assertTrue(response.body().contains("swagger-ui.css"));
                assertTrue(response.body().contains("swagger-ui-bundle.js"));
                assertTrue(response.body().contains("swagger-initializer.js"));
                assertTrue(response.body().contains("href=\"/openapi.yaml\""));
                assertFalse(response.body().contains("https://"), "The UI must not require remotely hosted assets");
            }
            for (var asset : Map.of(
                    "/swagger-ui/swagger-ui.css", "text/css",
                    "/swagger-ui/swagger-ui-bundle.js", "javascript",
                    "/swagger-ui/swagger-initializer.js", "javascript").entrySet()) {
                var response = request(client, base, "GET", asset.getKey());
                assertEquals(200, response.statusCode(), asset.getKey());
                assertTrue(response.headers().firstValue("Content-Type").orElseThrow().contains(asset.getValue()));
                assertEquals("nosniff", response.headers().firstValue("X-Content-Type-Options").orElseThrow());
                assertFalse(response.body().isBlank(), asset.getKey());
            }
            var initializer = request(client, base, "GET", "/swagger-ui/swagger-initializer.js").body().replaceAll("\\s", "");
            assertTrue(initializer.contains("url:\"/openapi.yaml\""));
            assertTrue(initializer.contains("validatorUrl:null"), "Do not send the contract to an external validator");
            assertTrue(initializer.contains("persistAuthorization:false"), "Access tokens must not be persisted by the UI");
            assertTrue(initializer.contains("queryConfigEnabled:false"), "URL parameters must not redirect the UI to another contract");

            var specification = request(client, base, "GET", "/openapi.yaml");
            assertEquals(200, specification.statusCode());
            assertEquals("application/yaml", specification.headers().firstValue("Content-Type").orElseThrow());
            assertEquals(readContract(), YAML.readTree(specification.body()));

            for (String path : Set.of("/workflows", "/swagger-ui/missing.js", "/swagger-ui/../openapi.yaml",
                    "/swagger-ui/%2e%2e/openapi.yaml", "/swagger-ui/%2e%2e%2fopenapi.yaml")) {
                assertEquals(401, request(client, base, "GET", path).statusCode(), path);
            }
            for (String path : Set.of("/openapi.yaml", "/swagger-ui/", "/swagger-ui/swagger-ui-bundle.js")) {
                assertEquals(401, request(client, base, "POST", path).statusCode(), path);
            }
        }
    }

    @Test void contractCoversRuntimeOperationsAndHasResolvableReferencesAndCorrectSecurity() throws Exception {
        var document = readContract();
        assertEquals("3.0.3", document.path("openapi").asText());
        assertEquals("/", document.path("servers").path(0).path("url").asText());
        var bearer = document.at("/components/securitySchemes/bearerAuth");
        assertEquals("http", bearer.path("type").asText());
        assertEquals("bearer", bearer.path("scheme").asText());
        assertReferences(document, document);

        var expected = Map.ofEntries(
                Map.entry("/workflows", Set.of("get", "post")),
                Map.entry("/workflows/{id}", Set.of("get")),
                Map.entry("/workflows/{id}/audit", Set.of("get")),
                Map.entry("/workflows/{id}/cancel", Set.of("post")),
                Map.entry("/workflows/{id}/replay", Set.of("post")),
                Map.entry("/workflows/{id}/claim", Set.of("post")),
                Map.entry("/workflows/{id}/migration/preview", Set.of("post")),
                Map.entry("/workflows/{id}/migrate", Set.of("post")),
                Map.entry("/workflows/{id}/tasks/{task}/start", Set.of("post")),
                Map.entry("/workflows/{id}/tasks/{task}/heartbeat", Set.of("post")),
                Map.entry("/workflows/{id}/tasks/{task}/complete", Set.of("post")),
                Map.entry("/workflows/{id}/tasks/{task}/fail", Set.of("post")),
                Map.entry("/definitions/{name}/versions", Set.of("get", "post")),
                Map.entry("/definitions", Set.of("get", "post")),
                Map.entry("/definitions/{name}", Set.of("get")),
                Map.entry("/drafts", Set.of("get", "post")),
                Map.entry("/drafts/{id}", Set.of("get", "put", "delete")),
                Map.entry("/definitions/validate", Set.of("post")),
                Map.entry("/definitions/{name}/versions/preview", Set.of("post")),
                Map.entry("/workers", Set.of("get")),
                Map.entry("/workers/register", Set.of("post")),
                Map.entry("/workers/heartbeat", Set.of("post")),
                Map.entry("/schedules", Set.of("get", "post")),
                Map.entry("/schedules/{id}", Set.of("get", "put", "delete")),
                Map.entry("/console/auth/config", Set.of("get")),
                Map.entry("/metrics", Set.of("get")),
                Map.entry("/health/live", Set.of("get")),
                Map.entry("/health/ready", Set.of("get")));
        var paths = document.path("paths");
        assertEquals(expected.keySet(), fieldNames(paths));
        var operationIds = new HashSet<String>();
        for (var route : expected.entrySet()) {
            var pathItem = paths.path(route.getKey());
            var methods = fieldNames(pathItem);
            methods.retainAll(HTTP_METHODS);
            assertEquals(route.getValue(), methods, route.getKey());
            for (String method : methods) {
                var operation = pathItem.path(method);
                String operationId = operation.path("operationId").asText();
                assertFalse(operationId.isBlank(), route.getKey());
                assertTrue(operationIds.add(operationId), "Duplicate operationId: " + operationId);
                assertTrue(operation.path("responses").isObject(), operationId);
                var security = operation.has("security") ? operation.path("security") : document.path("security");
                assertTrue(security.isArray(), operationId);
                if (route.getKey().startsWith("/health/") || route.getKey().equals("/console/auth/config")) {
                    assertEquals(0, security.size(), operationId);
                } else {
                    assertEquals(1, security.size(), operationId);
                    assertTrue(security.path(0).path("bearerAuth").isArray(), operationId);
                    assertEquals(0, security.path(0).path("bearerAuth").size(), "HTTP bearer requirements cannot contain OAuth scopes");
                    assertFalse(operation.path("x-required-scope").asText().isBlank(), operationId);
                }
            }
        }
    }

    @Test void workflowExamplesCanActuallyBeSubmittedUsingTheTransportCodec() throws Exception {
        var document = readContract();
        var mediaType = document.path("paths").path("/workflows").path("post")
                .path("requestBody").path("content").path("application/json");
        var examples = mediaType.path("examples");
        assertTrue(examples.size() >= 2, "Provide a dependency DAG and a routed workflow example");
        var codec = new JsonCodec();
        boolean dependencyGraph = false;
        boolean routedGraph = false;
        for (var entry : examples.properties()) {
            var definition = codec.read(entry.getValue().path("value").toString(), WorkflowDefinition.class);
            assertFalse(definition.tasks().isEmpty(), entry.getKey());
            if (definition.graph() == null) dependencyGraph = true; else routedGraph = true;
            var encoded = JSON.readTree(codec.write(definition));
            for (var task : encoded.path("tasks")) {
                assertTrue(task.path("timeout").isNumber(), "Transport Duration values are numeric seconds");
                assertTrue(task.path("timeout").doubleValue() > 0);
                assertTrue(task.path("retryPolicy").path("initialDelay").isNumber());
                assertTrue(task.path("retryPolicy").path("maxDelay").isNumber());
            }
            assertEquals(definition, codec.read(encoded.toString(), WorkflowDefinition.class));
        }
        assertTrue(dependencyGraph, "Include a dependency DAG example");
        assertTrue(routedGraph, "Include a routed graph example");
    }

    private static JsonNode readContract() throws Exception {
        try (var stream = SwaggerDocumentationTest.class.getResourceAsStream("/openapi.yaml")) {
            assertNotNull(stream, "The runtime distribution must contain the OpenAPI YAML");
            return YAML.readTree(stream);
        }
    }

    private static void assertReferences(JsonNode document, JsonNode node) {
        if (node.isObject()) {
            if (node.has("$ref")) {
                String reference = node.path("$ref").asText();
                assertTrue(reference.startsWith("#/"), "External contract reference: " + reference);
                assertFalse(document.at(reference.substring(1)).isMissingNode(), "Unresolved contract reference: " + reference);
            }
            node.elements().forEachRemaining(child -> assertReferences(document, child));
        } else if (node.isArray()) {
            node.elements().forEachRemaining(child -> assertReferences(document, child));
        }
    }

    private static Set<String> fieldNames(JsonNode node) {
        var names = new HashSet<String>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private static <T> T unusedPort(Class<T> type) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, args) -> {
            throw new IllegalStateException("Documentation must not call engine ports: " + method.getName());
        }));
    }

    private static HttpResponse<String> request(HttpClient client, URI base, String method, String path) throws Exception {
        // String concatenation deliberately preserves traversal segments for the allow-list checks.
        var request = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(10))
                .method(method, HttpRequest.BodyPublishers.noBody()).build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
