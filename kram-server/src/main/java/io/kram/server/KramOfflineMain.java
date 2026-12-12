package io.kram.server;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import io.kram.engine.application.RuntimeService;
import io.kram.engine.application.WorkflowService;
import io.kram.engine.domain.ExecutionLimits;
import io.kram.persistence.postgres.PostgresWorkflowRepository;
import io.kram.security.JwtAuthenticator;
import io.kram.server.http.KramHttpServer;
import io.kram.server.json.JsonCodec;
import io.kram.server.metrics.PrometheusMetrics;
import io.kram.server.scheduling.CronScheduleCalculator;
import io.kram.worker.execution.LocalWorker;
import io.kram.worker.handler.TaskHandler;
import io.kram.worker.handler.TaskHandlerProvider;
import io.kram.worker.http.HttpTaskClient;
import org.postgresql.ds.PGSimpleDataSource;
import javax.sql.DataSource;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Desktop composition root. PostgreSQL and Java lifecycle are owned by the native parent. */
public final class KramOfflineMain {
    private KramOfflineMain() { }

    public static void main(String[] arguments) throws Exception {
        var source = new PGSimpleDataSource();
        String url = System.getenv("KRAM_OFFLINE_DB_URL");
        if (url == null || !url.matches("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/postgres")) {
            throw new IllegalArgumentException("Offline PostgreSQL must be bound to IPv4 loopback");
        }
        source.setURL(url); source.setUser("postgres");
        source.setPassword(java.util.Objects.requireNonNull(System.getenv("KRAM_OFFLINE_DB_PASSWORD"), "Offline database password required"));
        source.setConnectTimeout(10); source.setSocketTimeout(30);
        try (var running = start(source)) {
            var shutdown = new Thread(running::close, "kram-offline-shutdown");
            Runtime.getRuntime().addShutdownHook(shutdown);
            try {
                // This private pipe goes to the native parent. Never put this token in log files.
                System.out.println("KRAM_READY " + new JsonCodec().write(Map.of("port", running.port(), "token", running.operatorToken())));
                System.out.flush();
                // EOF also shuts down: a crashed or closed parent cannot leave an API process running.
                try (var input = new BufferedReader(new InputStreamReader(System.in))) {
                    while (true) { String command = input.readLine(); if (command == null || command.equals("stop")) break; }
                }
            } finally { try { Runtime.getRuntime().removeShutdownHook(shutdown); } catch (IllegalStateException ignored) { } }
        }
    }

    public static Running start(DataSource source) throws Exception { return new Running(source); }

    public static final class Running implements AutoCloseable {
        private final KramHttpServer server;
        private final RuntimeHost host;
        private final LocalWorker worker;
        private final HttpClient http;
        private final ThreadPoolExecutor pool;
        private final ScheduledExecutorService timers;
        private final AtomicBoolean closed = new AtomicBoolean();
        private final String operatorToken;
        private UUID cursor;

        private Running(DataSource source) throws Exception {
            var clock = Clock.systemUTC();
            var repository = new PostgresWorkflowRepository(source); repository.migrateSchema();
            var metrics = new PrometheusMetrics(repository);
            var workflows = new WorkflowService(repository, clock, new ExecutionLimits(4, Map.of()), metrics);
            var runtime = new RuntimeService(repository, workflows, new CronScheduleCalculator(), clock, metrics);
            var key = new RSAKeyGenerator(2048).keyID(UUID.randomUUID().toString()).generate();
            var authentication = new JwtAuthenticator(() -> new JWKSet(key.toPublicJWK()), Set::of, "kram-offline", "kram", clock);
            operatorToken = token(key, "offline-operator", "human", "kram:admin", clock);
            var handlers = new HashMap<String, TaskHandler>();
            handlers.put("echo", context -> context.assignment().task().input());
            handlers.put("fail", context -> { throw new IllegalStateException(context.assignment().task().input().getOrDefault("message", "Requested local test failure")); });
            for (var provider : ServiceLoader.load(TaskHandlerProvider.class)) provider.handlers().forEach((type, handler) -> {
                if (handlers.putIfAbsent(type, handler) != null) throw new IllegalArgumentException("Duplicate local handler type: " + type);
            });
            server = new KramHttpServer(new InetSocketAddress("127.0.0.1", 0), null, false, authentication, workflows, runtime, metrics, clock);
            http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
            server.start();
            var client = new HttpTaskClient(URI.create("http://127.0.0.1:" + server.port()), "offline-worker",
                    () -> { try { return token(key, "offline-worker", "worker", "worker:register workflow:read task:claim task:act", clock); }
                            catch (Exception error) { throw new IllegalStateException(error); } }, http);
            var lifetime = Duration.ofSeconds(60);
            try { client.register(handlers.keySet(), lifetime); }
            catch (RuntimeException failure) { server.close(); http.close(); throw failure; }
            worker = new LocalWorker(client, "offline-worker", Duration.ofSeconds(30), handlers, true);
            pool = new ThreadPoolExecutor(4, 4, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(64), Thread.ofVirtual().factory());
            host = new RuntimeHost(runtime, null);
            timers = Executors.newScheduledThreadPool(2, Thread.ofVirtual().factory());
            timers.scheduleWithFixedDelay(() -> safe(() -> client.heartbeatWorker(lifetime)), 10, 10, TimeUnit.SECONDS);
            timers.scheduleWithFixedDelay(() -> safe(() -> {
                var page = runtime.activeWorkflows(cursor, 100);
                for (var workflow : page) for (int index = 0; index < 4; index++) {
                    try { pool.execute(() -> safe(() -> worker.runOnce(workflow.id()))); }
                    catch (java.util.concurrent.RejectedExecutionException full) { break; }
                }
                cursor = page.isEmpty() ? null : page.getLast().id();
            }), 0, 250, TimeUnit.MILLISECONDS);
        }

        public int port() { return server.port(); }
        public String operatorToken() { return operatorToken; }
        @Override public void close() {
            if (!closed.compareAndSet(false, true)) return;
            timers.shutdownNow(); pool.shutdown();
            try { if (!pool.awaitTermination(25, TimeUnit.SECONDS)) pool.shutdownNow(); }
            catch (InterruptedException interrupted) { pool.shutdownNow(); Thread.currentThread().interrupt(); }
            worker.close(); host.close(); server.close(); http.close();
        }
    }

    private static void safe(Runnable operation) {
        try { operation.run(); }
        catch (RuntimeException error) { System.getLogger(KramOfflineMain.class.getName()).log(System.Logger.Level.WARNING, "Offline runtime will retry durable work", error); }
    }

    private static String token(RSAKey key, String subject, String kind, String scopes, Clock clock) throws Exception {
        var now = clock.instant();
        var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(), new JWTClaimsSet.Builder()
                .issuer("kram-offline").audience("kram").subject(subject).claim("actor_kind", kind).claim("scope", scopes)
                .jwtID(UUID.randomUUID().toString()).issueTime(Date.from(now)).expirationTime(Date.from(now.plus(Duration.ofDays(30)))).build());
        jwt.sign(new RSASSASigner(key)); return jwt.serialize();
    }
}
