package io.kram.server;

import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.*;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.*;
import io.kram.api.dto.WorkflowSummary;
import io.kram.engine.application.*;
import io.kram.engine.domain.*;
import io.kram.persistence.json.JsonCodec;
import io.kram.persistence.memory.InMemoryWorkflowRepository;
import io.kram.security.*;
import io.kram.server.http.KramHttpServer;
import io.kram.server.metrics.PrometheusMetrics;
import io.kram.server.scheduling.CronScheduleCalculator;
import io.kram.worker.execution.LocalWorker;
import io.kram.worker.http.HttpTaskClient;
import org.junit.jupiter.api.*;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

class HttpRuntimeIT {
    private static Path certificates;
    private static char[] password;
    private static RSAKey key;
    private static io.zonky.test.db.postgres.embedded.EmbeddedPostgres postgres;
    private final JsonCodec json = new JsonCodec();

    @BeforeAll static void certificates() throws Exception {
        var root = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        if (!Files.exists(root.resolve("scripts/provision-dev.py"))) root = root.getParent();
        certificates = root.resolve("kram-server/target/tls-" + UUID.randomUUID());
        var suffix = System.getProperty("os.name").startsWith("Windows") ? ".exe" : "";
        var binary = Path.of(System.getProperty("java.home"), "bin");
        var process = new ProcessBuilder("python", root.resolve("scripts/provision-dev.py").toString(), "--output", certificates.toString(),
                "--skip-identities", "--java", binary.resolve("java" + suffix).toString(), "--keytool", binary.resolve("keytool" + suffix).toString())
                .redirectErrorStream(true).start();
        assertTrue(process.waitFor(60, TimeUnit.SECONDS), "Certificate provisioning timed out");
        assertEquals(0, process.exitValue(), new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
        password = Files.readString(certificates.resolve("secrets/tls-password")).toCharArray();
        key = new RSAKeyGenerator(2048).keyID("test").generate();
        postgres = io.zonky.test.db.postgres.embedded.EmbeddedPostgres.builder().setPort(0).start();
    }
    @AfterAll static void stopDatabase() throws Exception { if (postgres != null) postgres.close(); }
    private HttpClient client(String identity) {
        return HttpClient.newBuilder().sslContext(TlsContexts.load(certificates.resolve("certs/" + identity + ".p12"), password,
                certificates.resolve("certs/trust.p12"), password)).connectTimeout(Duration.ofSeconds(5)).build();
    }
    private static String token(String subject, String kind, String scope) throws Exception {
        var now = Instant.now();
        var token = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("test").build(), new JWTClaimsSet.Builder()
                .issuer("test").audience("kram").subject(subject).claim("actor_kind", kind).claim("scope", scope).jwtID(UUID.randomUUID().toString())
                .issueTime(Date.from(now)).expirationTime(Date.from(now.plusSeconds(300))).build());
        token.sign(new RSASSASigner(key)); return token.serialize();
    }
    private HttpResponse<String> request(HttpClient client, URI base, String method, String path, String token, Object body) throws Exception {
        var request = HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(10)).header("Content-Type", "application/json");
        if (token != null) request.header("Authorization", "Bearer " + token);
        return client.send(request.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(json.write(body))).build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test void remoteWorkerExecutesThroughMtlsJwtAndEnginePorts() throws Exception {
        var repository = new io.kram.persistence.postgres.PostgresWorkflowRepository(postgres.getPostgresDatabase()); repository.migrateSchema(); var clock = Clock.systemUTC();
        var metrics = new PrometheusMetrics(repository); var engine = new WorkflowService(repository, clock, ExecutionLimits.UNLIMITED, metrics);
        var runtime = new RuntimeService(repository, engine, new CronScheduleCalculator(), clock);
        var auth = new JwtAuthenticator(() -> new JWKSet(key.toPublicJWK()), Set::of, "test", "kram", clock);
        try (var server = new KramHttpServer(new InetSocketAddress("127.0.0.1", 0),
                () -> TlsContexts.load(certificates.resolve("certs/server.p12"), password, certificates.resolve("certs/trust.p12"), password), true, auth, engine, runtime, repository, metrics, clock)) {
            server.start(); var base = URI.create("https://localhost:" + server.port());
            var operator = client("operator"); String admin = token("operator", "human", "kram:admin");
            assertEquals(401, request(operator, base, "GET", "/workflows", null, null).statusCode());
            var definition = new WorkflowDefinition("remote", List.of(GraphWorkflowIT.task("task", "machine")), 1);
            var submitted = request(operator, base, "POST", "/workflows", admin, definition);
            assertEquals(201, submitted.statusCode()); var id = json.read(submitted.body(), WorkflowSummary.class).id();
            String workerToken = token("local-worker", "worker", "worker:register workflow:read task:claim task:act");
            var tasks = new HttpTaskClient(base, "local-worker", () -> workerToken, client("local-worker"));
            tasks.register(Set.of("echo"), Duration.ofMinutes(1));
            try (var worker = new LocalWorker(tasks, "local-worker", Duration.ofSeconds(30), Map.of("echo", context -> Map.of("result", "remote")), true)) {
                assertTrue(worker.runOnce(id));
            }
            assertEquals(WorkflowStatus.COMPLETED, engine.get(id).status());
            assertEquals(403, request(client("local-worker"), base, "GET", "/workflows/" + id + "/audit", workerToken, null).statusCode());
            var audit = request(operator, base, "GET", "/workflows/" + id + "/audit", admin, null);
            assertTrue(audit.body().contains("local-worker")); assertFalse(submitted.body().contains("auditTrail"));
            assertEquals(401, request(client("local-worker"), base, "GET", "/workflows", admin, null).statusCode(), "Certificate/JWT subject mismatch must fail");
            assertTrue(request(operator, base, "GET", "/metrics", admin, null).body().contains("kram_workflows_finished_total"));
        }
    }

    @Test void taskOwnershipAndScopesAreEnforced() throws Exception {
        var repository = new InMemoryWorkflowRepository(); var clock = Clock.systemUTC(); var engine = new WorkflowService(repository, clock);
        var runtime = new RuntimeService(repository, engine, new CronScheduleCalculator(), clock); var metrics = new PrometheusMetrics(repository);
        var auth = new JwtAuthenticator(() -> new JWKSet(key.toPublicJWK()), Set::of, "test", "kram", clock);
        try (var server = new KramHttpServer(new InetSocketAddress("127.0.0.1", 0), null, false, auth, engine, runtime, repository, metrics, clock)) {
            server.start(); var base = URI.create("http://127.0.0.1:" + server.port()); var client = HttpClient.newHttpClient();
            String admin = token("operator", "human", "kram:admin"); String reader = token("reader", "human", "workflow:read");
            var definition = new WorkflowDefinition("human", List.of(GraphWorkflowIT.task("review", "human")), 1);
            assertEquals(403, request(client, base, "POST", "/workflows", reader, definition).statusCode());
            var id = json.read(request(client, base, "POST", "/workflows", admin, definition).body(), WorkflowSummary.class).id();
            var claim = engine.claim(id, new Actor("human", "operator"), Set.of("human"), Set.of(), Duration.ofMinutes(1)).orElseThrow();
            String another = token("another", "human", "task:act");
            assertEquals(403, request(client, base, "POST", "/workflows/" + id + "/tasks/review/start", another, Map.of("token", claim.lease().token())).statusCode());
            assertEquals(204, request(client, base, "POST", "/workflows/" + id + "/tasks/review/start", admin, Map.of("token", claim.lease().token())).statusCode());
            var completion = Map.of("token", claim.lease().token(), "output", Map.of("approved", "yes"));
            assertEquals(204, request(client, base, "POST", "/workflows/" + id + "/tasks/review/complete", admin, completion).statusCode());
            assertEquals(204, request(client, base, "POST", "/workflows/" + id + "/tasks/review/complete", admin, completion).statusCode());
        }
    }
}
