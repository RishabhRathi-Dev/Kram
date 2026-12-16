package io.kram.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.*;
import io.kram.api.dto.WorkflowSummary;
import io.kram.engine.application.WorkflowService;
import io.kram.engine.domain.*;
import io.kram.engine.port.in.WorkflowOperations;
import io.kram.persistence.memory.InMemoryWorkflowRepository;
import io.kram.security.JwtAuthenticator;
import io.kram.server.http.DefinitionValidation;
import io.kram.server.http.KramHttpServer;
import io.kram.server.json.JsonCodec;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.*;
import java.net.http.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class HttpDefinitionTest {
    private static final Actor AUTHOR = new Actor("human", "designer");
    private static final JsonCodec JSON = new JsonCodec();

    @Test void validatePublishAndDeliberatelyRunImportedDiamond() throws Exception {
        try (var fixture = new Fixture()) {
            String imported = example("diamond.json");
            var definition = JSON.read(imported, WorkflowDefinition.class);
            var validated = fixture.request("/definitions/validate", imported, "definition:write");
            assertEquals(200, validated.statusCode());
            assertEquals(new DefinitionValidation.Result(true, List.of()), JSON.read(validated.body(), DefinitionValidation.Result.class));
            assertTrue(fixture.calls.isEmpty(), "Validation must not invoke engine operations");
            assertTrue(fixture.repository.definition(definition.name()).isEmpty());
            fixture.assertNoRuns();

            var published = fixture.request("/definitions", imported, "definition:write");
            assertEquals(201, published.statusCode(), published.body());
            assertEquals(definition, JSON.read(published.body(), WorkflowDefinition.class));
            assertEquals(List.of("register"), fixture.calls);
            assertEquals(List.of(definition, AUTHOR), fixture.lastArguments);
            var revision = fixture.repository.history(definition.name()).getFirst();
            assertEquals(AUTHOR, revision.actor());
            assertEquals(definition, revision.definition());
            assertNull(revision.migration());
            fixture.assertNoRuns();

            assertEquals(409, fixture.request("/definitions", imported, "definition:write").statusCode());
            assertEquals(List.of(revision), fixture.repository.history(definition.name()));
            fixture.assertNoRuns();

            var started = fixture.request("/workflows", published.body(), "workflow:write");
            assertEquals(201, started.statusCode(), started.body());
            var summary = JSON.read(started.body(), WorkflowSummary.class);
            assertEquals(definition, fixture.engine.get(summary.id()).definition());
            assertEquals(1, fixture.repository.scanActive(null, 100).size());
            assertEquals(1, fixture.repository.outboxStats().pending());
            assertEquals(List.of(revision), fixture.repository.history(definition.name()), "Starting a run must retain the publication author and timestamp");

            var edited = JSON.read(published.body(), ObjectNode.class);
            edited.withArray("tasks").get(0).withObject("/input").put("message", "changed after publication");
            assertEquals(400, fixture.request("/workflows", edited.toString(), "workflow:write").statusCode());
            assertEquals(1, fixture.repository.scanActive(null, 100).size());
        }
    }

    @Test void optionalSubmissionKeyRecoversTheRunWithoutRepeatingItsEffects() throws Exception {
        try (var fixture = new Fixture()) {
            String body = example("diamond.json");
            String key = "orders:Batch_1.7-a";
            String scope = "workflow:write";
            assertEquals(403, fixture.request("POST", "/workflows", body, "workflow:read", key).statusCode());
            for (var invalid : List.of("", "two keys", "first,second", "x".repeat(129))) {
                assertEquals(400, fixture.request("POST", "/workflows", body, scope, invalid).statusCode());
            }
            assertEquals(400, fixture.request("POST", "/workflows", body, scope, key, key).statusCode());
            fixture.assertNoRuns();

            var initial = fixture.request("POST", "/workflows", body, scope, key);
            assertEquals(201, initial.statusCode());
            var id = JSON.read(initial.body(), WorkflowSummary.class).id();
            var cancelled = fixture.engine.cancel(id, AUTHOR);
            var outbox = fixture.repository.outboxStats();
            // A different representation of the same parsed definition is a valid retry.
            var retry = fixture.request("POST", "/workflows", JSON.write(cancelled.definition()), scope, key);
            assertEquals(200, retry.statusCode());
            assertEquals(WorkflowSummary.from(cancelled), JSON.read(retry.body(), WorkflowSummary.class));
            var conflict = fixture.request("POST", "/workflows", example("parallel-loop.json"), scope, key);
            assertEquals(409, conflict.statusCode());
            assertTrue(conflict.body().contains("Idempotency-Key"));
            assertFalse(conflict.body().contains(key));
            assertEquals(outbox, fixture.repository.outboxStats());
            assertEquals(List.of(cancelled), fixture.repository.scanWorkflows(null, 100, null, null));
            for (int i = 0; i < 2; i++) assertEquals(201, fixture.request("/workflows", body, scope).statusCode());
            assertEquals(2, fixture.repository.scanActive(null, 100).size());
        }
    }

    @Test void validationReportsTaskFieldDependencyAndGraphIssuesWithoutWriting() throws Exception {
        try (var fixture = new Fixture()) {
            String diamond = example("diamond.json");
            var timeout = JSON.read(diamond, ObjectNode.class);
            ((ObjectNode) timeout.path("tasks").path(0)).put("timeout", "PT0S");
            fixture.assertIssue(timeout.toString(), "/tasks/0/timeout", "validate");

            var duration = JSON.read(diamond, ObjectNode.class);
            ((ObjectNode) duration.path("tasks").path(1)).put("timeout", "not a duration");
            fixture.assertIssue(duration.toString(), "/tasks/1/timeout", "a");

            var dependency = JSON.read(diamond, ObjectNode.class);
            ((ObjectNode) dependency.path("tasks").path(1)).putArray("dependencies").add("missing");
            fixture.assertIssue(dependency.toString(), "/tasks/1/dependencies", "a");

            var duplicate = JSON.read(diamond, ObjectNode.class);
            ((ObjectNode) duplicate.path("tasks").path(1)).put("id", "validate");
            fixture.assertIssue(duplicate.toString(), "/tasks/1/id", "validate");

            var cyclic = JSON.read(diamond, ObjectNode.class);
            ((ObjectNode) cyclic.path("tasks").path(0)).putArray("dependencies").add("finish");
            fixture.assertIssue(cyclic.toString(), "/tasks", null);

            var graph = JSON.read(example("parallel-loop.json"), ObjectNode.class);
            ((ObjectNode) graph.path("graph").path("edges").path(0)).put("to", "missing");
            fixture.assertIssue(graph.toString(), "/graph/edges/0/to", null);

            var name = JSON.read(diamond, ObjectNode.class).put("name", "");
            fixture.assertIssue(name.toString(), "/name", null);
            fixture.assertIssue(JSON.read(diamond, ObjectNode.class).put("unknown", true).toString(), "/unknown", null);
            fixture.assertIssue(JSON.read(diamond, ObjectNode.class).put("tasks", 42).toString(), "/tasks", null);
            for (boolean explicitNull : List.of(false, true)) {
                for (String field : List.of("dependencies", "input", "timeout", "retryPolicy")) {
                    var missing = JSON.read(diamond, ObjectNode.class);
                    var task = (ObjectNode) missing.path("tasks").path(0);
                    if (explicitNull) task.putNull(field); else task.remove(field);
                    fixture.assertIssue(missing.toString(), "/tasks/0/" + field, "validate");
                }
                for (String field : List.of("initialDelay", "maxDelay")) {
                    var missing = JSON.read(diamond, ObjectNode.class);
                    var retry = (ObjectNode) missing.path("tasks").path(0).path("retryPolicy");
                    if (explicitNull) retry.putNull(field); else retry.remove(field);
                    fixture.assertIssue(missing.toString(), "/tasks/0/retryPolicy/" + field, "validate");
                }
            }
            fixture.assertIssue("null", "", null);
            fixture.assertIssue("[]", "", null);
            fixture.assertIssue("{}", "/name", null);
            assertTrue(fixture.calls.isEmpty());
            assertTrue(fixture.repository.history("diamond").isEmpty());
            fixture.assertNoRuns();
        }
    }

    @Test void validationAcceptsDocumentedDurationFormatsAndIsIndependentOfPublicationState() throws Exception {
        try (var fixture = new Fixture()) {
            var definition = JSON.read(example("diamond.json"), WorkflowDefinition.class);
            String numericDurations = JSON.write(definition);
            assertTrue(JSON.read(numericDurations, JsonNode.class).path("tasks").path(0).path("timeout").isNumber());
            assertTrue(JSON.read(fixture.request("/definitions/validate", numericDurations, "definition:write").body(), DefinitionValidation.Result.class).valid());
            assertEquals(201, fixture.request("/definitions", numericDurations, "definition:write").statusCode());
            int calls = fixture.calls.size();
            assertTrue(JSON.read(fixture.request("/definitions/validate", numericDurations, "definition:write").body(), DefinitionValidation.Result.class).valid());
            var laterRevision = JSON.read(numericDurations, ObjectNode.class).put("revision", 2);
            assertTrue(JSON.read(fixture.request("/definitions/validate", laterRevision.toString(), "definition:write").body(), DefinitionValidation.Result.class).valid());
            assertEquals(calls, fixture.calls.size(), "Validation does not check name availability or publication state");
            fixture.assertNoRuns();
        }
    }

    @Test void publicationRequiresFirstRevisionAndBothEndpointsRequireDefinitionWriteScope() throws Exception {
        try (var fixture = new Fixture()) {
            String definition = example("diamond.json");
            for (String route : List.of("/definitions", "/definitions/validate")) {
                assertEquals(401, fixture.request(route, definition, null).statusCode());
                assertEquals(403, fixture.request(route, definition, "workflow:write").statusCode());
                assertEquals(400, fixture.request(route, "{", "definition:write").statusCode());
                assertEquals(400, fixture.request(route, definition + " {}", "definition:write").statusCode());
            }
            assertTrue(fixture.calls.isEmpty());
            String revisionTwo = JSON.read(definition, ObjectNode.class).put("revision", 2).toString();
            assertEquals(400, fixture.request("/definitions", revisionTwo, "definition:write").statusCode());
            assertTrue(fixture.repository.history("diamond").isEmpty());
            fixture.assertNoRuns();
        }
    }

    @Test void validationPreservesNanosecondPrecisionOfNumericDurationTokens() throws Exception {
        try (var fixture = new Fixture()) {
            var candidate = JSON.read(example("diamond.json"), ObjectNode.class);
            var retry = (ObjectNode) candidate.path("tasks").path(0).path("retryPolicy");
            retry.put("initialDelay", "PRECISE_INITIAL");
            retry.put("maxDelay", "PRECISE_MAX");
            String invalid = candidate.toString().replace("\"PRECISE_INITIAL\"", "123456789.123456789")
                    .replace("\"PRECISE_MAX\"", "123456789.123456788");
            assertThrows(IllegalArgumentException.class, () -> JSON.read(invalid, WorkflowDefinition.class));
            fixture.assertIssue(invalid, "/tasks/0/retryPolicy", "validate");
            assertEquals(400, fixture.request("/definitions", invalid, "definition:write").statusCode());
            assertTrue(fixture.calls.isEmpty());
            fixture.assertNoRuns();

            String valid = candidate.toString().replace("\"PRECISE_INITIAL\"", "123456789.123456788")
                    .replace("\"PRECISE_MAX\"", "123456789.123456789");
            var result = fixture.request("/definitions/validate", valid, "definition:write");
            assertEquals(200, result.statusCode());
            assertTrue(JSON.read(result.body(), DefinitionValidation.Result.class).valid());
            var published = fixture.request("/definitions", valid, "definition:write");
            assertEquals(201, published.statusCode(), published.body());
            var canonical = JSON.read(published.body(), WorkflowDefinition.class);
            assertEquals(Duration.ofSeconds(123456789, 123456788), canonical.tasks().getFirst().retryPolicy().initialDelay());
            assertEquals(Duration.ofSeconds(123456789, 123456789), canonical.tasks().getFirst().retryPolicy().maxDelay());
            fixture.assertNoRuns();
        }
    }

    @Test void catalogAndDraftsAreScopedVersionedAndSeparateFromPublication() throws Exception {
        try (var fixture = new Fixture()) {
            assertEquals(201, fixture.request("/definitions", example("diamond.json"), "definition:write").statusCode());
            var catalog = fixture.request("GET", "/definitions?limit=1", null, "workflow:read");
            assertEquals(200, catalog.statusCode());
            assertEquals("diamond", JSON.read(catalog.body(), JsonNode.class).path(0).path("name").asText());
            assertEquals("[]", fixture.request("GET", "/definitions?after=diamond", null, "workflow:read").body());
            assertEquals(200, fixture.request("GET", "/definitions/diamond", null, "workflow:read").statusCode());
            assertEquals(403, fixture.request("GET", "/definitions", null, "definition:write").statusCode());
            assertEquals(400, fixture.request("GET", "/definitions?limit=1&limit=2", null, "workflow:read").statusCode());

            String create = """
                    {"name":"Unfinished design","definition":{"name":"","tasks":[],"timeout":123456789.123456789},
                     "editor":{"positions":{"task":{"x":25,"y":50}},"zoom":1.25}}
                    """;
            assertEquals(403, fixture.request("POST", "/drafts", create, "workflow:write").statusCode());
            var created = fixture.request("POST", "/drafts", create, "definition:write");
            assertEquals(201, created.statusCode(), created.body());
            var draft = JSON.read(created.body(), JsonNode.class);
            String id = draft.path("id").asText();
            assertEquals(0, draft.path("version").asLong());
            assertEquals(AUTHOR.id(), draft.path("actor").path("id").asText());
            assertTrue(created.body().contains("123456789.123456789"), "Draft transport must preserve nanoseconds");
            assertEquals(200, fixture.request("GET", "/drafts/" + id, null, "definition:write").statusCode());
            assertEquals(403, fixture.request("GET", "/drafts/" + id, null, "workflow:read").statusCode());
            assertEquals(1, JSON.read(fixture.request("GET", "/drafts?limit=1", null, "definition:write").body(), JsonNode.class).size());
            assertEquals("[]", fixture.request("GET", "/drafts?after=" + id, null, "definition:write").body());
            var change = JSON.read(create, ObjectNode.class).put("expectedVersion", 0).put("name", "Reviewed draft");
            var saved = fixture.request("PUT", "/drafts/" + id, change.toString(), "definition:write");
            assertEquals(200, saved.statusCode());
            assertEquals(1, JSON.read(saved.body(), JsonNode.class).path("version").asLong());
            assertEquals(409, fixture.request("PUT", "/drafts/" + id, change.toString(), "definition:write").statusCode());
            assertEquals(409, fixture.request("DELETE", "/drafts/" + id + "?version=0", null, "definition:write").statusCode());
            assertEquals(400, fixture.request("DELETE", "/drafts/" + id, null, "definition:write").statusCode());
            assertEquals(204, fixture.request("DELETE", "/drafts/" + id + "?version=1", null, "definition:write").statusCode());
            assertEquals(404, fixture.request("GET", "/drafts/" + id, null, "definition:write").statusCode());
            assertEquals(400, fixture.request("POST", "/drafts", "{\"name\":\"bad\",\"definition\":[]}", "definition:write").statusCode());
            assertEquals(1, fixture.repository.history("diamond").size());
            fixture.assertNoRuns();
        }
    }

    private static String example(String name) throws Exception {
        Path root = Path.of(System.getProperty("user.dir"));
        if (!Files.isDirectory(root.resolve("examples"))) root = root.getParent();
        return Files.readString(root.resolve("examples").resolve(name));
    }

    private static final class Fixture implements AutoCloseable {
        final InMemoryWorkflowRepository repository = new InMemoryWorkflowRepository();
        final Clock clock = Clock.systemUTC();
        final WorkflowService engine = new WorkflowService(repository, clock);
        final List<String> calls = new java.util.concurrent.CopyOnWriteArrayList<>();
        volatile List<Object> lastArguments;
        final HttpClient client = HttpClient.newHttpClient();
        final com.nimbusds.jose.jwk.RSAKey key;
        final KramHttpServer server;
        final URI base;

        Fixture() throws Exception {
            key = new RSAKeyGenerator(2048).keyID("definitions").generate();
            var auth = new JwtAuthenticator(() -> new JWKSet(key.toPublicJWK()), Set::of, "test", "kram", clock);
            var port = (WorkflowOperations) Proxy.newProxyInstance(WorkflowOperations.class.getClassLoader(), new Class<?>[]{WorkflowOperations.class}, (proxy, method, args) -> {
                calls.add(method.getName());
                lastArguments = Arrays.asList(args);
                try { return method.invoke(engine, args); }
                catch (InvocationTargetException failure) { throw failure.getCause(); }
            });
            server = new KramHttpServer(new InetSocketAddress("127.0.0.1", 0), null, false, auth, port, null, null, clock);
            server.start(); base = URI.create("http://127.0.0.1:" + server.port());
        }

        HttpResponse<String> request(String path, String body, String scope) throws Exception {
            return request("POST", path, body, scope);
        }
        HttpResponse<String> request(String method, String path, String body, String scope, String... keys) throws Exception {
            var request = HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(10)).header("Content-Type", "application/json");
            for (var value : keys) request.header("Idempotency-Key", value);
            if (scope != null) {
                var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("definitions").build(), new JWTClaimsSet.Builder()
                        .issuer("test").audience("kram").subject(AUTHOR.id()).claim("actor_kind", AUTHOR.kind()).claim("scope", scope)
                        .jwtID(UUID.randomUUID().toString()).issueTime(Date.from(clock.instant())).expirationTime(Date.from(clock.instant().plusSeconds(300))).build());
                jwt.sign(new RSASSASigner(key)); request.header("Authorization", "Bearer " + jwt.serialize());
            }
            return client.send(request.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
        }

        void assertIssue(String body, String path, String taskId) throws Exception {
            var response = request("/definitions/validate", body, "definition:write");
            assertEquals(200, response.statusCode(), response.body());
            var result = JSON.read(response.body(), DefinitionValidation.Result.class);
            assertFalse(result.valid());
            assertEquals(1, result.issues().size());
            assertEquals(path, result.issues().getFirst().path(), response.body());
            assertEquals(taskId, result.issues().getFirst().taskId());
            assertFalse(result.issues().getFirst().message().isBlank());
        }

        void assertNoRuns() {
            assertTrue(repository.scanActive(null, 100).isEmpty());
            assertEquals(0, repository.outboxStats().pending());
        }

        @Override public void close() { server.close(); client.close(); }
    }
}
