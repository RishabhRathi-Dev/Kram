package io.kram.server;

import com.nimbusds.jose.jwk.JWKSet;
import io.kram.engine.application.*;
import io.kram.engine.domain.ExecutionLimits;
import io.kram.persistence.postgres.PostgresWorkflowRepository;
import io.kram.security.JwtAuthenticator;
import io.kram.security.RemoteJwks;
import io.kram.server.configuration.Auth0Config;
import io.kram.server.configuration.Environment;
import io.kram.server.http.KramHttpServer;
import io.kram.server.messaging.OutboxDispatcher;
import io.kram.server.metrics.PrometheusMetrics;
import io.kram.server.scheduling.CronScheduleCalculator;
import org.postgresql.ds.PGSimpleDataSource;
import java.net.InetSocketAddress;
import java.nio.file.*;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.CountDownLatch;

/** Production composition root: infrastructure depends inward on engine-owned ports. */
public final class KramServerMain {
    private KramServerMain() { }
    public static void main(String[] args) throws Exception {
        var clock = Clock.systemUTC();
        var source = new PGSimpleDataSource(); source.setURL(Environment.required("KRAM_DB_URL")); source.setUser(Environment.required("KRAM_DB_USER"));
        source.setPassword(Environment.secret("KRAM_DB_PASSWORD")); source.setConnectTimeout(5); source.setSocketTimeout(30);
        var repository = new PostgresWorkflowRepository(source); repository.migrateSchema();
        var metrics = new PrometheusMetrics(repository);
        var perType = new HashMap<String, Integer>();
        var configuredLimits = Environment.value("KRAM_TYPE_LIMITS", "");
        if (!configuredLimits.isBlank()) for (var entry : configuredLimits.split(",")) { var parts = entry.split(":", 2); perType.put(parts[0], Integer.parseInt(parts[1])); }
        var workflows = new WorkflowService(repository, clock, new ExecutionLimits(Environment.integer("KRAM_WORKER_LIMIT", 16), perType), metrics);
        var runtime = new RuntimeService(repository, workflows, new CronScheduleCalculator(), clock, metrics);
        var auth0 = Auth0Config.from(System.getenv());
        var revokedFile = Environment.optionalPath("KRAM_JWT_REVOKED");
        java.util.function.Supplier<Set<String>> revocations = () -> {
            if (revokedFile == null) return Set.of();
            try { return Set.copyOf(Files.readAllLines(revokedFile)); } catch (Exception failure) { throw new IllegalStateException("Cannot load token revocations", failure); }
        };
        var remoteKeys = auth0.enabled() ? new RemoteJwks(auth0.jwksUri(), clock) : null;
        JwtAuthenticator authentication;
        if (auth0.enabled()) {
            authentication = new JwtAuthenticator(remoteKeys::key, revocations, auth0.issuer(), auth0.audience(), clock, JwtAuthenticator.TokenProfile.AUTH0);
        } else {
            var keyFile = Path.of(Environment.required("KRAM_JWT_JWKS"));
            authentication = new JwtAuthenticator(() -> {
                try { return JWKSet.parse(Files.readString(keyFile)); } catch (Exception failure) { throw new IllegalStateException("Cannot load JWT verification keys", failure); }
            }, revocations, Environment.required("KRAM_JWT_ISSUER"), Environment.required("KRAM_JWT_AUDIENCE"), clock);
        }
        boolean insecure = Boolean.parseBoolean(Environment.value("KRAM_HTTP_INSECURE", "false"));
        boolean mtls = Boolean.parseBoolean(Environment.value("KRAM_MTLS", "false"));
        if (mtls && Environment.optionalPath("KRAM_TLS_TRUSTSTORE") == null) throw new IllegalArgumentException("mTLS requires an explicit truststore");
        var broker = Environment.broker(Environment.value("KRAM_NODE_ID", UUID.randomUUID().toString()));
        var dispatcher = broker.publisher() == null ? null : new OutboxDispatcher(repository, broker.publisher(), Environment.value("KRAM_TOPIC", "kram-workflows"), clock,
                broker.subscriber() == null ? null : metrics);
        var server = new KramHttpServer(new InetSocketAddress(Environment.value("KRAM_BIND", insecure ? "127.0.0.1" : "0.0.0.0"), Environment.integer("KRAM_PORT", 8443)),
                insecure ? null : () -> Environment.tls("KRAM_TLS", true), mtls, authentication, workflows, runtime, metrics, clock, auth0);
        var host = new RuntimeHost(runtime, dispatcher);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> { server.close(); host.close(); broker.close(); if (remoteKeys != null) remoteKeys.close(); }, "kram-shutdown"));
        server.start(); System.out.println("Kram listening on port " + server.port() + " with PostgreSQL persistence");
        new CountDownLatch(1).await();
    }
}
