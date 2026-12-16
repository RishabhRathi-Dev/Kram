package io.kram.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import io.kram.broker.Message;
import io.kram.broker.MessageCodec;
import io.kram.engine.application.RuntimeService;
import io.kram.engine.application.WorkflowService;
import io.kram.engine.domain.Actor;
import io.kram.engine.domain.DispatchEvent;
import io.kram.engine.domain.WorkflowStatus;
import io.kram.persistence.memory.InMemoryWorkflowRepository;
import io.kram.security.JwtAuthenticator;
import io.kram.server.http.KramHttpServer;
import io.kram.server.json.JsonCodec;
import io.kram.server.metrics.PrometheusMetrics;
import io.kram.server.scheduling.CronScheduleCalculator;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Runs the documented Python programs against the real authenticated HTTP adapter. */
@Timeout(90)
class PythonExamplesIT {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static RSAKey signingKey;
    @TempDir Path temporary;

    @BeforeAll static void signingKey() throws Exception {
        signingKey = new RSAKeyGenerator(2048).keyID("python-examples").generate();
    }

    @Test void pythonSubmitsExecutesAndObservesAnOrderThroughHttp() throws Exception {
        var repository = new InMemoryWorkflowRepository();
        var clock = Clock.systemUTC();
        var workflows = new WorkflowService(repository, clock);
        var runtime = new RuntimeService(repository, workflows, new CronScheduleCalculator(), clock);
        var auth = new JwtAuthenticator(() -> new JWKSet(signingKey.toPublicJWK()), Set::of, "test", "kram", clock);
        var operatorToken = writeToken("operator", "human", "workflow:write workflow:read audit:read");
        var workerToken = writeToken("python-worker", "worker", "worker:register workflow:read task:claim task:act");
        try (var server = new KramHttpServer(new InetSocketAddress("127.0.0.1", 0), null, false,
                auth, workflows, runtime, new PrometheusMetrics(repository), clock)) {
            server.start();
            String url = "http://127.0.0.1:" + server.port();
            String[] submit = {"examples/python/submit.py", "--url", url, "--token-file", operatorToken.toString(),
                    "--event", "examples/python/order-placed.json", "--idempotency-key", "order.placed:1001"};
            var submitted = run("submit", submit);
            UUID id = UUID.fromString(JSON.readTree(submitted).path("id").asText());
            var state = temporary.resolve("worker-state");

            // Start the separate observer before the worker; all three processes use only HTTP/JSON.
            try (var observer = start("events", "examples/python/events.py", "--url", url,
                    "--token-file", operatorToken.toString(), "--workflow", id.toString(), "--timeout", "30")) {
                run("worker", "examples/python/worker.py", "--url", url, "--token-file", workerToken.toString(),
                        "--workflow", id.toString(), "--state-dir", state.toString(), "--timeout", "30");
                String observed = observer.await();
                var result = workflows.get(id);
                assertEquals(WorkflowStatus.COMPLETED, result.status());
                assertEquals(Set.of("validate/order", "price/order", "receipt/order"), result.tasks().keySet());
                assertEquals("49.80", result.tasks().get("price/order").output().get("total"));
                assertEquals("49.80", result.tasks().get("receipt/order").output().get("total"));

                var completions = result.auditTrail().stream().filter(event -> event.action().equals("COMPLETED")).toList();
                assertEquals(3, completions.size());
                assertTrue(completions.stream().allMatch(event -> event.actor().equals(new Actor("worker", "python-worker"))));
                assertEquals(new Actor("human", "operator"), result.auditTrail().getFirst().actor());

                List<JsonNode> events = new ArrayList<>();
                for (String line : observed.lines().filter(value -> !value.isBlank()).toList()) events.add(JSON.readTree(line));
                assertEquals(3, events.stream().filter(event -> event.path("action").asText().equals("COMPLETED")).count());
                assertTrue(events.stream().anyMatch(event -> event.path("status").asText().equals("COMPLETED")));
                assertTrue(events.stream().filter(event -> event.path("action").asText().equals("COMPLETED"))
                        .allMatch(event -> event.path("actor").path("id").asText().equals("python-worker")));

                String executionKey = id + "/" + result.tasks().get("receipt/order").executionKey();
                String filename = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                        .digest(executionKey.getBytes(StandardCharsets.UTF_8))) + ".json";
                var receipt = JSON.readTree(Files.readString(state.resolve("receipts").resolve(filename)));
                assertEquals("order-1001", receipt.path("orderId").asText());
                assertEquals("49.80", receipt.path("total").asText());
                try (var receipts = Files.list(state.resolve("receipts"))) {
                    assertEquals(1, receipts.count(), "A single logical receipt must produce a single local effect");
                }
            }
            var retried = JSON.readTree(run("resubmit", submit));
            assertEquals(id.toString(), retried.path("id").asText());
            assertEquals("COMPLETED", retried.path("status").asText());
            assertEquals(1, runtime.workflows(null, 100, null, null).size());
        }
    }

    @Test void pythonDecodesTheActualJavaBrokerEnvelope() throws Exception {
        var event = new DispatchEvent(UUID.fromString("fedcba98-7654-3210-9234-567890abcdef"),
                UUID.randomUUID(), 42, Instant.parse("2026-01-02T03:04:05Z"));
        String payload = new JsonCodec().write(event);
        var message = new Message(event.id(), "kram-workflows", event.workflowId().toString(),
                payload.getBytes(StandardCharsets.UTF_8), Map.of("type", "workflow.changed", "source", "caf\u00e9"));
        var fixture = temporary.resolve("java-envelope.bin");
        Files.write(fixture, MessageCodec.encode(message));
        String program = "import json,sys; from pathlib import Path; sys.path.insert(0, 'examples/python'); "
                + "from events import decode_envelope; message=decode_envelope(Path(sys.argv[1]).read_bytes()); "
                + "message['payload']=json.loads(message['payload'].decode('utf-8')); print(json.dumps(message))";
        var decoded = JSON.readTree(run("envelope", "-c", program, fixture.toString()));
        assertEquals(event.id().toString(), decoded.path("id").asText());
        assertEquals(message.topic(), decoded.path("topic").asText());
        assertEquals(message.key(), decoded.path("key").asText());
        assertEquals("workflow.changed", decoded.path("headers").path("type").asText());
        assertEquals("caf\u00e9", decoded.path("headers").path("source").asText());
        assertEquals(JSON.readTree(payload), decoded.path("payload"));
    }

    @Test void pythonPreviewsAndPublishesAReviewedMigrationThroughHttp() throws Exception {
        var repository = new InMemoryWorkflowRepository();
        var clock = Clock.systemUTC();
        var workflows = new WorkflowService(repository, clock);
        var auth = new JwtAuthenticator(() -> new JWKSet(signingKey.toPublicJWK()), Set::of, "test", "kram", clock);
        var operatorToken = writeToken("designer", "human", "definition:write");
        var original = new io.kram.engine.domain.WorkflowDefinition("python/migration",
                List.of(GraphWorkflowIT.task("review", "human")), 1);
        var instance = workflows.submit(original);
        var next = new io.kram.engine.domain.WorkflowDefinition(original.name(), original.tasks(), 1, 2, null);
        var definitionFile = temporary.resolve("next.json");
        Files.writeString(definitionFile, new JsonCodec().write(next));
        var planFile = temporary.resolve("migration.json");
        try (var server = new KramHttpServer(new InetSocketAddress("127.0.0.1", 0), null, false,
                auth, workflows, null, null, clock)) {
            server.start();
            String url = "http://127.0.0.1:" + server.port();
            var preview = JSON.readTree(run("migration-preview", "examples/python/migrate.py", "--url", url,
                    "--token-file", operatorToken.toString(), "--definition", definitionFile.toString(), "--plan-out", planFile.toString()));
            assertTrue(preview.path("migratable").asBoolean());
            assertEquals(preview.path("migration"), JSON.readTree(Files.readString(planFile)));
            assertEquals(instance, workflows.get(instance.id()));
            var result = JSON.readTree(run("migration-publish", "examples/python/migrate.py", "--url", url,
                    "--token-file", operatorToken.toString(), "--definition", definitionFile.toString(),
                    "--migration", planFile.toString(), "--publish"));
            assertTrue(result.path("published").asBoolean());
            assertEquals(next, workflows.get(instance.id()).definition());
            assertEquals(2, workflows.history(original.name()).size());
            assertEquals(new Actor("human", "designer"), workflows.history(original.name()).getLast().actor());
        }
    }

    @Test void pythonKeepsOldInstancesAndMigratesAcrossSeveralPublishedRevisions() throws Exception {
        var repository = new InMemoryWorkflowRepository();
        var clock = Clock.systemUTC();
        var workflows = new WorkflowService(repository, clock);
        var auth = new JwtAuthenticator(() -> new JWKSet(signingKey.toPublicJWK()), Set::of, "test", "kram", clock);
        var operatorToken = writeToken("designer", "human", "definition:write");
        var original = new io.kram.engine.domain.WorkflowDefinition("python/long-running",
                List.of(GraphWorkflowIT.task("review", "human")), 1);
        var instance = workflows.submit(original);
        var plan = new io.kram.engine.domain.MigrationPlan(Map.of("review", io.kram.engine.domain.MigrationPlan.Node.keep("review")), null);
        var planFile = temporary.resolve("route-step.json");
        Files.writeString(planFile, new JsonCodec().write(plan));
        try (var server = new KramHttpServer(new InetSocketAddress("127.0.0.1", 0), null, false,
                auth, workflows, null, null, clock)) {
            server.start();
            String url = "http://127.0.0.1:" + server.port();
            for (int revision : List.of(2, 3)) {
                var next = new io.kram.engine.domain.WorkflowDefinition(original.name(), original.tasks(), 1, revision, null);
                var definitionFile = temporary.resolve("definition-" + revision + ".json");
                Files.writeString(definitionFile, new JsonCodec().write(next));
                var result = JSON.readTree(run("publish-v" + revision, "examples/python/migrate.py", "--url", url,
                        "--token-file", operatorToken.toString(), "--definition", definitionFile.toString(),
                        "--migration", planFile.toString(), "--keep-existing", "--publish"));
                assertTrue(result.path("published").asBoolean());
                assertEquals(instance, workflows.get(instance.id()));
            }
            var preview = JSON.readTree(run("preview-old", "examples/python/migrate.py", "--url", url,
                    "--token-file", operatorToken.toString(), "--workflow", instance.id().toString()));
            assertTrue(preview.path("migratable").asBoolean());
            assertEquals(1, preview.path("fromRevision").asInt());
            assertEquals(3, preview.path("toRevision").asInt());
            assertTrue(preview.path("migration").isNull());
            var result = JSON.readTree(run("migrate-old", "examples/python/migrate.py", "--url", url,
                    "--token-file", operatorToken.toString(), "--workflow", instance.id().toString(),
                    "--target-revision", preview.path("toRevision").asText(),
                    "--expected-version", preview.path("instances").get(0).path("version").asText(), "--apply"));
            assertTrue(result.path("migrated").asBoolean());
            assertEquals(3, workflows.get(instance.id()).definition().revision());
            assertFalse(workflows.get(instance.id()).terminal());
            assertEquals(2, workflows.get(instance.id()).auditTrail().stream().filter(event -> event.action().equals("MIGRATED")).count());
        }
    }

    private Path writeToken(String subject, String kind, String scope) throws Exception {
        var now = Instant.now();
        var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(signingKey.getKeyID()).build(),
                new JWTClaimsSet.Builder().issuer("test").audience("kram").subject(subject).claim("actor_kind", kind)
                        .claim("scope", scope).jwtID(UUID.randomUUID().toString()).issueTime(Date.from(now))
                        .expirationTime(Date.from(now.plusSeconds(300))).build());
        jwt.sign(new RSASSASigner(signingKey));
        return Files.writeString(temporary.resolve(subject + ".token"), jwt.serialize());
    }

    private String run(String name, String... arguments) throws Exception {
        try (var process = start(name, arguments)) { return process.await(); }
    }

    private PythonProcess start(String name, String... arguments) throws Exception {
        var command = new ArrayList<>(List.of(System.getProperty("python.executable", "python")));
        command.addAll(List.of(arguments));
        var stdout = temporary.resolve(name + ".stdout");
        var stderr = temporary.resolve(name + ".stderr");
        var builder = new ProcessBuilder(command).directory(root().toFile())
                .redirectOutput(stdout.toFile()).redirectError(stderr.toFile());
        builder.environment().put("PYTHONUTF8", "1");
        builder.environment().put("PYTHONDONTWRITEBYTECODE", "1");
        return new PythonProcess(name, builder.start(), stdout, stderr);
    }

    private record PythonProcess(String name, Process process, Path stdout, Path stderr) implements AutoCloseable {
        String await() throws Exception {
            assertTrue(process.waitFor(40, TimeUnit.SECONDS), () -> name + " timed out");
            assertEquals(0, process.exitValue(), () -> name + " failed:\n" + read(stderr) + read(stdout));
            return Files.readString(stdout);
        }
        private static String read(Path path) {
            try { return Files.readString(path); } catch (Exception failure) { return failure.toString(); }
        }
        @Override public void close() throws InterruptedException {
            if (process.isAlive()) { process.destroyForcibly(); process.waitFor(5, TimeUnit.SECONDS); }
        }
    }

    private static Path root() {
        for (Path path = Path.of(System.getProperty("user.dir")).toAbsolutePath(); path != null; path = path.getParent()) {
            if (Files.isRegularFile(path.resolve("scripts/provision-dev.py"))) return path;
        }
        throw new IllegalStateException("Cannot find the Kram repository root");
    }
}
