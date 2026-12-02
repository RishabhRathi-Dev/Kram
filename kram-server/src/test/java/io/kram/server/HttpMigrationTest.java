package io.kram.server;

import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.*;
import io.kram.api.workflow.WorkflowApi;
import io.kram.engine.application.WorkflowService;
import io.kram.engine.domain.*;
import io.kram.persistence.memory.InMemoryWorkflowRepository;
import io.kram.security.JwtAuthenticator;
import io.kram.server.http.KramHttpServer;
import io.kram.server.json.JsonCodec;
import org.junit.jupiter.api.Test;
import java.net.*;
import java.net.http.*;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class HttpMigrationTest {
    private static final Actor AUTHOR = new Actor("human", "designer");
    private static final Duration LEASE = Duration.ofMinutes(5);

    @Test void consumerCanPreviewPublishAndContinueOldInstances() throws Exception {
        try (var fixture = new Fixture()) {
            var a = task("a", Set.of()); var b = task("b", Set.of("a"));
            var v1 = new WorkflowDefinition("migration", List.of(a, b), 1);
            var live = fixture.engine.submit(v1); var done = fixture.engine.submit(v1);
            fixture.finish(live.id()); fixture.finish(done.id()); fixture.finish(done.id());
            var oldLease = fixture.engine.claim(live.id(), "worker", LEASE).orElseThrow();
            var before = fixture.engine.get(live.id()); var outbox = fixture.repository.outboxStats();
            var v2 = new WorkflowDefinition("migration", List.of(a, b, task("c", Set.of("b"))), 1, 2, null);
            var response = fixture.request("/definitions/migration/versions/preview", Map.of("definition", v2), "definition:write");
            assertEquals(200, response.statusCode(), response.body());
            var preview = fixture.json.read(response.body(), MigrationPreview.class);
            assertTrue(preview.migratable()); assertEquals(2, preview.instanceCount());
            assertEquals(MigrationPlan.Node.keep("b"), preview.migration().nodes().get("b"));
            assertFalse(response.body().contains(oldLease.lease().token().toString()));
            assertFalse(response.body().contains("private-output"));
            assertEquals(before, fixture.engine.get(live.id()));
            assertEquals(outbox, fixture.repository.outboxStats());
            assertEquals(1, fixture.engine.history(v1.name()).size());
            var local = new WorkflowApi(fixture.engine).preview(v2, preview.migration(), AUTHOR);
            assertTrue(local.migratable()); assertEquals(preview.migration(), local.migration());

            var published = fixture.request("/definitions/migration/versions",
                    new KramHttpServer.PublishRequest(v2, preview.migration()), "definition:write");
            assertEquals(201, published.statusCode(), published.body());
            assertEquals(v2, fixture.engine.get(live.id()).definition());
            assertEquals(WorkflowStatus.COMPLETED, fixture.engine.get(done.id()).status());
            assertEquals(TaskStatus.SKIPPED, fixture.engine.get(done.id()).tasks().get("c").status());
            assertEquals(oldLease.executionKey(), fixture.engine.get(live.id()).tasks().get("b").executionKey());
            assertThrows(LeaseRejectedException.class, () -> fixture.engine.complete(live.id(), "b", oldLease.lease().token(), Map.of()));
            fixture.finish(live.id()); fixture.finish(live.id());
            assertEquals(WorkflowStatus.COMPLETED, fixture.engine.get(live.id()).status());
            assertEquals(AUTHOR, fixture.engine.history(v1.name()).getLast().actor());
        }
    }

    @Test void previewExplainsBlockersAndPublicationRevalidatesCurrentInstances() throws Exception {
        try (var fixture = new Fixture()) {
            var review = task("review", Set.of()); var end = task("end", Set.of());
            var v1 = new WorkflowDefinition("routed", List.of(review, end), 1, 1,
                    new WorkflowGraph("review", "end", List.of(new WorkflowGraph.Edge("review", "default", "end"))));
            var live = fixture.engine.submit(v1);
            var v2 = new WorkflowDefinition("routed", List.of(review), 1, 2, new WorkflowGraph("review", "review", List.of()));
            var plan = new MigrationPlan(Map.of("review", MigrationPlan.Node.keep("review"), "end", MigrationPlan.Node.remove()), null);
            var request = new KramHttpServer.PublishRequest(v2, plan);
            var initial = fixture.request("/definitions/routed/versions/preview", request, "definition:write");
            assertTrue(fixture.json.read(initial.body(), MigrationPreview.class).migratable());
            fixture.finish(live.id()); // The old instance moves to the node being removed after the preview.
            var before = fixture.engine.get(live.id()); var outbox = fixture.repository.outboxStats();
            assertEquals(400, fixture.request("/definitions/routed/versions", request, "definition:write").statusCode());
            assertEquals(before, fixture.engine.get(live.id()));
            assertEquals(outbox, fixture.repository.outboxStats());
            assertEquals(1, fixture.engine.history("routed").size());
            var blocked = fixture.request("/definitions/routed/versions/preview", request, "definition:write");
            assertEquals(200, blocked.statusCode());
            var preview = fixture.json.read(blocked.body(), MigrationPreview.class);
            assertFalse(preview.migratable());
            assertFalse(preview.instances().getFirst().blockers().isEmpty());
            assertEquals(live.id(), preview.instances().getFirst().workflowId());
            var resumed = new KramHttpServer.PublishRequest(v2, new MigrationPlan(plan.nodes(), "review"));
            assertTrue(fixture.json.read(fixture.request("/definitions/routed/versions/preview", resumed, "definition:write").body(), MigrationPreview.class).migratable());
            assertEquals(201, fixture.request("/definitions/routed/versions", resumed, "definition:write").statusCode());
            fixture.finish(live.id());
            assertEquals(WorkflowStatus.COMPLETED, fixture.engine.get(live.id()).status());
        }
    }

    @Test void previewRequiresDesignerScopeAndPublicationRequiresAnExplicitPlan() throws Exception {
        try (var fixture = new Fixture()) {
            var v1 = new WorkflowDefinition("scoped", List.of(task("a", Set.of())), 1);
            fixture.engine.submit(v1);
            var v2 = new WorkflowDefinition("scoped", v1.tasks(), 1, 2, null);
            var body = Map.of("definition", v2);
            assertEquals(401, fixture.request("/definitions/scoped/versions/preview", body, null).statusCode());
            assertEquals(403, fixture.request("/definitions/scoped/versions/preview", body, "workflow:read").statusCode());
            assertEquals(400, fixture.request("/definitions/wrong/versions/preview", body, "definition:write").statusCode());
            assertEquals(400, fixture.request("/definitions/scoped/versions", body, "definition:write").statusCode());
            assertEquals(1, fixture.engine.history("scoped").size());
            var missing = new WorkflowDefinition("missing", v1.tasks(), 1, 2, null);
            assertEquals(404, fixture.request("/definitions/missing/versions/preview", Map.of("definition", missing), "definition:write").statusCode());
        }
    }

    @Test void longRunningInstanceCanStayOnV1AndMigrateToReviewedV3AfterV4IsPublished() throws Exception {
        try (var fixture = new Fixture()) {
            var a = task("a", Set.of()); var b = task("b", Set.of("a"));
            var v1 = new WorkflowDefinition("long-running", List.of(a, b), 1);
            var old = fixture.engine.submit(v1);
            fixture.finish(old.id());
            var pinned = fixture.engine.get(old.id());
            var plan = new MigrationPlan(Map.of("a", MigrationPlan.Node.keep("a"), "b", MigrationPlan.Node.keep("b")), null);
            for (int revision : List.of(2, 3)) {
                var next = new WorkflowDefinition(v1.name(), v1.tasks(), 1, revision, null);
                assertEquals(201, fixture.request("/definitions/long-running/versions",
                        new KramHttpServer.PublishRequest(next, plan, PublicationMode.KEEP_EXISTING), "definition:write").statusCode());
            }
            assertEquals(pinned, fixture.engine.get(old.id()));
            var latest = fixture.engine.history(v1.name()).getLast().definition();
            var shortLived = fixture.engine.submit(latest);
            fixture.finish(shortLived.id()); fixture.finish(shortLived.id());
            assertEquals(WorkflowStatus.COMPLETED, fixture.engine.get(shortLived.id()).status());
            assertEquals(3, fixture.engine.get(shortLived.id()).definition().revision());

            String path = "/workflows/" + old.id();
            var response = fixture.request(path + "/migration/preview", Map.of(), "definition:write");
            assertEquals(200, response.statusCode(), response.body());
            var preview = fixture.json.read(response.body(), MigrationPreview.class);
            assertTrue(preview.migratable()); assertEquals(1, preview.fromRevision()); assertEquals(3, preview.toRevision());
            assertNull(preview.migration(), "Saved routes must not be presented as interchangeable direct mappings");
            assertEquals(List.of(2, 3), preview.instances().getFirst().appliedRevisions());
            assertEquals(403, fixture.request(path + "/migration/preview", Map.of(), "workflow:read").statusCode());
            assertEquals(400, fixture.request(path + "/migrate", Map.of("targetRevision", 3), "definition:write").statusCode());
            assertEquals(400, fixture.request(path + "/migrate", Map.of("expectedVersion", pinned.version()), "definition:write").statusCode());
            var oldLease = fixture.engine.claim(old.id(), "old-worker", LEASE).orElseThrow();
            assertEquals(409, fixture.request(path + "/migrate", Map.of("targetRevision", 3,
                    "expectedVersion", preview.instances().getFirst().version()), "definition:write").statusCode());

            var api = new WorkflowApi(fixture.engine);
            preview = api.previewMigration(old.id(), 0, null, AUTHOR);
            var v4 = new WorkflowDefinition(v1.name(), v1.tasks(), 1, 4, null);
            assertTrue(api.preview(v4, plan, PublicationMode.KEEP_EXISTING, AUTHOR).migratable());
            api.publish(v4, plan, PublicationMode.KEEP_EXISTING, AUTHOR);
            var migratedResponse = fixture.request(path + "/migrate", Map.of("targetRevision", preview.toRevision(),
                    "expectedVersion", preview.instances().getFirst().version()), "definition:write");
            assertEquals(200, migratedResponse.statusCode(), migratedResponse.body());
            var migrated = fixture.engine.get(old.id());
            assertEquals(3, migrated.definition().revision(), "A later publication must not silently change the reviewed target");
            assertEquals(oldLease.executionKey(), migrated.tasks().get("b").executionKey());
            assertThrows(LeaseRejectedException.class, () -> fixture.engine.complete(old.id(), "b", oldLease.lease().token(), Map.of()));
            var outbox = fixture.repository.outboxStats();
            api.migrate(old.id(), migrated.version(), 3, null, AUTHOR);
            assertEquals(migrated, fixture.engine.get(old.id()));
            assertEquals(outbox, fixture.repository.outboxStats());
            fixture.finish(old.id());
            assertEquals(WorkflowStatus.COMPLETED, fixture.engine.get(old.id()).status());
        }
    }

    @Test void directMappingCanBypassAnIncompatibleHistoricalGraphStep() throws Exception {
        try (var fixture = new Fixture()) {
            var review = task("review", Set.of()); var end = task("end", Set.of());
            var v1 = new WorkflowDefinition("direct", List.of(review, end), 1, 1,
                    new WorkflowGraph("review", "end", List.of(new WorkflowGraph.Edge("review", "default", "end"))));
            var old = fixture.engine.submit(v1);
            var v2 = new WorkflowDefinition("direct", List.of(end), 1, 2, new WorkflowGraph("end", "end", List.of()));
            fixture.engine.publish(v2, new MigrationPlan(Map.of("review", MigrationPlan.Node.remove(), "end", MigrationPlan.Node.keep("end")), null),
                    PublicationMode.KEEP_EXISTING, AUTHOR);
            var v3 = new WorkflowDefinition("direct", v1.tasks(), 1, 3, v1.graph());
            fixture.engine.publish(v3, new MigrationPlan(Map.of("end", MigrationPlan.Node.keep("end")), null), PublicationMode.KEEP_EXISTING, AUTHOR);
            String path = "/workflows/" + old.id();
            var blocked = fixture.json.read(fixture.request(path + "/migration/preview", Map.of(), "definition:write").body(), MigrationPreview.class);
            assertFalse(blocked.migratable());
            assertEquals(old, fixture.engine.get(old.id()));
            var direct = new MigrationPlan(Map.of("review", MigrationPlan.Node.keep("review"), "end", MigrationPlan.Node.keep("end")), null);
            var preview = fixture.json.read(fixture.request(path + "/migration/preview", Map.of("migration", direct), "definition:write").body(), MigrationPreview.class);
            assertTrue(preview.migratable()); assertEquals(List.of(3), preview.instances().getFirst().appliedRevisions());
            assertEquals(200, fixture.request(path + "/migrate", Map.of("targetRevision", 3, "expectedVersion", old.version(), "migration", direct), "definition:write").statusCode());
            fixture.finish(old.id()); fixture.finish(old.id());
            assertEquals(WorkflowStatus.COMPLETED, fixture.engine.get(old.id()).status());
            assertEquals(3, fixture.engine.get(old.id()).definition().revision());
        }
    }

    private static TaskDefinition task(String id, Set<String> dependencies) {
        return new TaskDefinition(id, "echo", dependencies, Map.of(), Duration.ofHours(1), RetryPolicy.none(), 0);
    }

    private static final class Fixture implements AutoCloseable {
        final InMemoryWorkflowRepository repository = new InMemoryWorkflowRepository();
        final Clock clock = Clock.systemUTC();
        final WorkflowService engine = new WorkflowService(repository, clock);
        final JsonCodec json = new JsonCodec();
        final HttpClient client = HttpClient.newHttpClient();
        final com.nimbusds.jose.jwk.RSAKey key;
        final KramHttpServer server;
        final URI base;

        Fixture() throws Exception {
            key = new RSAKeyGenerator(2048).keyID("migration").generate();
            var auth = new JwtAuthenticator(() -> new JWKSet(key.toPublicJWK()), Set::of, "test", "kram", clock);
            server = new KramHttpServer(new InetSocketAddress("127.0.0.1", 0), null, false, auth, engine, null, null, clock);
            server.start(); base = URI.create("http://127.0.0.1:" + server.port());
        }

        HttpResponse<String> request(String path, Object body, String scope) throws Exception {
            var request = HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(10)).header("Content-Type", "application/json");
            if (scope != null) {
                var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("migration").build(), new JWTClaimsSet.Builder()
                        .issuer("test").audience("kram").subject(AUTHOR.id()).claim("actor_kind", AUTHOR.kind()).claim("scope", scope)
                        .jwtID(UUID.randomUUID().toString()).issueTime(Date.from(clock.instant())).expirationTime(Date.from(clock.instant().plusSeconds(300))).build());
                jwt.sign(new RSASSASigner(key)); request.header("Authorization", "Bearer " + jwt.serialize());
            }
            return client.send(request.POST(HttpRequest.BodyPublishers.ofString(json.write(body))).build(), HttpResponse.BodyHandlers.ofString());
        }

        void finish(UUID id) {
            var assignment = engine.claim(id, "worker", LEASE).orElseThrow();
            engine.start(id, assignment.task().id(), assignment.lease().token());
            engine.complete(id, assignment.task().id(), assignment.lease().token(), Map.of("result", "private-output"));
        }

        @Override public void close() { server.close(); client.close(); }
    }
}
