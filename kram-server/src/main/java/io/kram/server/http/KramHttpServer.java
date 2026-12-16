package io.kram.server.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.*;
import io.kram.api.dto.WorkflowSummary;
import io.kram.engine.domain.*;
import io.kram.engine.port.RepositoryException;
import io.kram.engine.port.in.RuntimeOperations;
import io.kram.engine.port.in.WorkflowOperations;
import io.kram.security.*;
import io.kram.server.configuration.Auth0Config;
import io.kram.server.json.JsonCodec;
import io.kram.server.metrics.PrometheusMetrics;
import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;

/** Inbound transport: derives actor identity from JWT/mTLS and invokes engine ports. */
public final class KramHttpServer implements AutoCloseable {
    public record PublishRequest(WorkflowDefinition definition, MigrationPlan migration, PublicationMode mode) {
        public PublishRequest(WorkflowDefinition definition, MigrationPlan migration) { this(definition, migration, PublicationMode.MIGRATE_ALL); }
        public PublishRequest { if (mode == null) mode = PublicationMode.MIGRATE_ALL; }
    }
    public record InstanceMigrationRequest(int targetRevision, Long expectedVersion, MigrationPlan migration) { }
    public record ClaimRequest(long leaseSeconds, long generation) { }
    public record WorkerRequest(Set<String> kinds, Set<String> types, long lifetimeSeconds, long generation) { }
    public record TaskCommand(UUID token, Map<String, String> output, String outcome, String error, long leaseSeconds, long generation) { }
    public record ScheduleRequest(String definitionName, String cron, String zone, Instant at) { }
    public record ScheduleUpdateRequest(Long expectedVersion, String cron, String zone, Instant at, Boolean enabled) { }
    public record VersionRequest(long version) { }
    public record DraftRequest(String name, JsonNode definition, JsonNode editor, Long expectedVersion) { }
    public record DraftView(UUID id, String name, JsonNode definition, JsonNode editor, long version, Actor actor, Instant updatedAt) { }
    private final HttpServer server;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final Semaphore requests = new Semaphore(256);
    private final JwtAuthenticator authentication; private final WorkflowOperations workflows; private final RuntimeOperations runtime;
    private final PrometheusMetrics metrics; private final Clock clock; private final boolean mtls;
    private final JsonCodec json = new JsonCodec();
    private final Auth0Config auth0;

    public KramHttpServer(InetSocketAddress address, Supplier<SSLContext> tls, boolean mtls, JwtAuthenticator authentication,
                          WorkflowOperations workflows, RuntimeOperations runtime, PrometheusMetrics metrics, Clock clock) throws IOException {
        this(address, tls, mtls, authentication, workflows, runtime, metrics, clock, Auth0Config.disabled());
    }
    public KramHttpServer(InetSocketAddress address, Supplier<SSLContext> tls, boolean mtls, JwtAuthenticator authentication,
                          WorkflowOperations workflows, RuntimeOperations runtime, PrometheusMetrics metrics, Clock clock, Auth0Config auth0) throws IOException {
        this.authentication = authentication; this.workflows = workflows; this.runtime = runtime;
        this.metrics = metrics; this.clock = clock; this.mtls = mtls;
        this.auth0 = Objects.requireNonNull(auth0);
        if (tls == null) {
            if (!address.getAddress().isLoopbackAddress() || mtls) throw new IllegalArgumentException("Plain HTTP is restricted to loopback development");
            server = HttpServer.create(address, 128);
        } else {
            var https = HttpsServer.create(address, 128);
            https.setHttpsConfigurator(new HttpsConfigurator(tls.get()) {
                @Override public SSLContext getSSLContext() { return tls.get(); }
                @Override public void configure(HttpsParameters parameters) {
                    var settings = getSSLContext().getDefaultSSLParameters(); settings.setProtocols(new String[]{"TLSv1.3", "TLSv1.2"});
                    settings.setNeedClientAuth(mtls); parameters.setSSLParameters(settings);
                }
            });
            server = https;
        }
        server.setExecutor(executor); server.createContext("/", this::handle);
    }
    public void start() { server.start(); }
    public int port() { return server.getAddress().getPort(); }

    private void handle(HttpExchange exchange) throws IOException {
        boolean acquired = requests.tryAcquire();
        try {
            exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.getResponseHeaders().set("Connection", "close");
            if (!acquired) { send(exchange, 429, Map.of("error", "Server is busy")); return; }
            if (SwaggerDocumentation.serve(exchange)) return;
            if (exchange.getRequestURI().getRawPath().equals("/console/auth/config")) {
                if (!exchange.getRequestMethod().equals("GET")) {
                    exchange.getResponseHeaders().set("Allow", "GET"); send(exchange, 405, Map.of("error", "Method not allowed"));
                } else send(exchange, 200, auth0);
                return;
            }
            if (ConsoleAssets.serve(exchange, auth0)) return;
            var path = Arrays.stream(exchange.getRequestURI().getRawPath().split("/")).filter(s -> !s.isEmpty())
                    .map(s -> URLDecoder.decode(s.replace("+", "%2B"), StandardCharsets.UTF_8)).toList();
            String method = exchange.getRequestMethod();
            if (method.equals("GET") && path.equals(List.of("health", "live"))) { send(exchange, 200, Map.of("status", "UP")); return; }
            if (method.equals("GET") && path.equals(List.of("health", "ready"))) { boolean healthy = runtime.healthy(); send(exchange, healthy ? 200 : 503, Map.of("status", healthy ? "UP" : "DOWN")); return; }
            var principal = authentication.authenticate(exchange.getRequestHeaders().getFirst("Authorization"));
            if (mtls) verifyPeer(exchange, principal.actor().id());
            if (method.equals("GET") && path.equals(List.of("metrics"))) {
                principal.require("ops:read"); raw(exchange, 200, metrics.render(clock), "text/plain; version=0.0.4; charset=utf-8"); return;
            }
            if (method.equals("POST") && path.equals(List.of("workflows"))) {
                principal.require("workflow:write");
                var keys = exchange.getRequestHeaders().get("Idempotency-Key");
                if (keys != null && keys.size() != 1) throw new IllegalArgumentException("Expected one idempotency key");
                var definition = body(exchange, WorkflowDefinition.class);
                if (keys == null) {
                    send(exchange, 201, WorkflowSummary.from(workflows.submit(definition, principal.actor())));
                } else {
                    var result = workflows.submit(definition, principal.actor(), keys.getFirst());
                    send(exchange, result.created() ? 201 : 200, WorkflowSummary.from(result.workflow()));
                }
                return;
            }
            if (method.equals("GET") && path.equals(List.of("workflows"))) {
                principal.require("workflow:read"); var parameters = query(exchange.getRequestURI().getRawQuery());
                var after = parameters.containsKey("after") ? UUID.fromString(parameters.get("after")) : null;
                int limit = Integer.parseInt(parameters.getOrDefault("limit", "100"));
                if (parameters.getOrDefault("includeTerminal", "false").equals("true")) {
                    var status = parameters.containsKey("status") ? WorkflowStatus.valueOf(parameters.get("status")) : null;
                    send(exchange, 200, runtime.workflows(after, limit, parameters.get("definition"), status).stream().map(WorkflowSummary::from).toList()); return;
                }
                send(exchange, 200, runtime.activeWorkflows(after, limit).stream().map(w -> Map.of("id", w.id(), "status", w.status())).toList()); return;
            }
            if (method.equals("GET") && path.equals(List.of("definitions"))) {
                principal.require("workflow:read"); var parameters = query(exchange.getRequestURI().getRawQuery());
                send(exchange, 200, workflows.definitions(parameters.get("after"), Integer.parseInt(parameters.getOrDefault("limit", "100")))); return;
            }
            if (method.equals("GET") && path.size() == 2 && path.getFirst().equals("definitions")) {
                principal.require("workflow:read"); send(exchange, 200, workflows.definition(path.get(1))); return;
            }
            if (!path.isEmpty() && path.getFirst().equals("drafts") && path.size() <= 2) {
                principal.require("definition:write");
                if (path.size() == 1 && method.equals("GET")) {
                    var parameters = query(exchange.getRequestURI().getRawQuery());
                    UUID after = parameters.containsKey("after") ? UUID.fromString(parameters.get("after")) : null;
                    send(exchange, 200, workflows.drafts(after, Integer.parseInt(parameters.getOrDefault("limit", "100"))).stream().map(this::draftView).toList()); return;
                }
                if (path.size() == 2 && method.equals("GET")) {
                    send(exchange, 200, draftView(workflows.draft(UUID.fromString(path.get(1))))); return;
                }
                if (path.size() == 2 && method.equals("DELETE")) {
                    var parameters = query(exchange.getRequestURI().getRawQuery());
                    long version = Long.parseLong(Objects.requireNonNull(parameters.get("version")));
                    workflows.deleteDraft(UUID.fromString(path.get(1)), version, principal.actor()); send(exchange, 204, null); return;
                }
                if (path.size() == 1 && method.equals("POST") || path.size() == 2 && method.equals("PUT")) {
                    var command = body(exchange, DraftRequest.class);
                    if (command.definition() == null || !command.definition().isObject() || command.editor() != null && !command.editor().isObject()) throw new IllegalArgumentException("Draft definition and editor must be objects");
                    String definition = json.write(command.definition()), editor = command.editor() == null ? "{}" : json.write(command.editor());
                    var saved = path.size() == 1 ? workflows.createDraft(command.name(), definition, editor, principal.actor())
                            : workflows.updateDraft(UUID.fromString(path.get(1)), Objects.requireNonNull(command.expectedVersion()), command.name(), definition, editor, principal.actor());
                    send(exchange, path.size() == 1 ? 201 : 200, draftView(saved)); return;
                }
            }
            if (method.equals("POST") && path.equals(List.of("definitions"))) {
                principal.require("definition:write");
                send(exchange, 201, workflows.register(body(exchange, WorkflowDefinition.class), principal.actor())); return;
            }
            if (method.equals("POST") && path.equals(List.of("definitions", "validate"))) {
                principal.require("definition:write");
                send(exchange, 200, DefinitionValidation.validate(bodyText(exchange), json)); return;
            }
            if (path.size() == 3 && path.getFirst().equals("definitions") && path.get(2).equals("versions")) {
                if (method.equals("GET")) { principal.require("workflow:read"); send(exchange, 200, workflows.history(path.get(1))); return; }
                if (method.equals("POST")) {
                    principal.require("definition:write"); var command = body(exchange, PublishRequest.class);
                    if (!path.get(1).equals(command.definition().name())) throw new IllegalArgumentException("Definition name mismatch");
                    send(exchange, 201, workflows.publish(command.definition(), command.migration(), command.mode(), principal.actor())); return;
                }
            }
            if (method.equals("POST") && path.size() == 4 && path.getFirst().equals("definitions")
                    && path.get(2).equals("versions") && path.get(3).equals("preview")) {
                principal.require("definition:write"); var command = body(exchange, PublishRequest.class);
                if (!path.get(1).equals(command.definition().name())) throw new IllegalArgumentException("Definition name mismatch");
                send(exchange, 200, workflows.preview(command.definition(), command.migration(), command.mode(), principal.actor())); return;
            }
            if (path.size() >= 2 && path.getFirst().equals("workflows")) {
                UUID id = UUID.fromString(path.get(1));
                if (method.equals("GET") && path.size() == 2) { principal.require("workflow:read"); send(exchange, 200, WorkflowSummary.from(workflows.get(id))); return; }
                if (method.equals("POST") && path.size() == 4 && path.get(2).equals("migration") && path.get(3).equals("preview")) {
                    principal.require("definition:write"); var command = body(exchange, InstanceMigrationRequest.class);
                    send(exchange, 200, workflows.previewMigration(id, command.targetRevision(), command.migration(), principal.actor())); return;
                }
                if (method.equals("GET") && path.size() == 3 && path.get(2).equals("audit")) {
                    principal.require("audit:read"); var parameters = query(exchange.getRequestURI().getRawQuery());
                    long after = Long.parseLong(parameters.getOrDefault("after", "0")); int limit = Integer.parseInt(parameters.getOrDefault("limit", "100"));
                    if (after < 0 || limit < 1 || limit > 1000) throw new IllegalArgumentException("Invalid audit page");
                    send(exchange, 200, workflows.get(id).auditTrail().stream().filter(e -> e.sequence() > after).limit(limit).toList()); return;
                }
                if (method.equals("POST") && path.size() == 3) {
                    switch (path.get(2)) {
                        case "migrate" -> {
                            principal.require("definition:write"); var command = body(exchange, InstanceMigrationRequest.class);
                            send(exchange, 200, WorkflowSummary.from(workflows.migrate(id, Objects.requireNonNull(command.expectedVersion()),
                                    command.targetRevision(), command.migration(), principal.actor()))); return;
                        }
                        case "cancel" -> { principal.require("workflow:write"); send(exchange, 200, WorkflowSummary.from(workflows.cancel(id, principal.actor()))); return; }
                        case "replay" -> { principal.require("workflow:write"); send(exchange, 201, WorkflowSummary.from(workflows.replay(id, principal.actor()))); return; }
                        case "claim" -> {
                            principal.require("task:claim"); var command = body(exchange, ClaimRequest.class); var lease = seconds(command.leaseSeconds());
                            var assignment = runtime.claim(id, principal.actor(), command.generation(), lease);
                            if (assignment.isEmpty()) send(exchange, 204, null); else send(exchange, 200, assignment.get()); return;
                        }
                    }
                }
                if (method.equals("POST") && path.size() == 5 && path.get(2).equals("tasks")) {
                    principal.require("task:act"); String taskId = path.get(3); var command = body(exchange, TaskCommand.class);
                    switch (path.get(4)) {
                        case "start" -> runtime.start(id, taskId, command.token(), principal.actor(), command.generation());
                        case "heartbeat" -> runtime.heartbeat(id, taskId, command.token(), principal.actor(), command.generation(), seconds(command.leaseSeconds()));
                        case "complete" -> runtime.complete(id, taskId, command.token(), principal.actor(), command.generation(), command.output() == null ? Map.of() : command.output(), command.outcome() == null ? "default" : command.outcome());
                        case "fail" -> runtime.fail(id, taskId, command.token(), principal.actor(), command.generation(), command.error());
                        default -> throw new NoSuchElementException("Unknown task operation");
                    }
                    send(exchange, 204, null); return;
                }
            }
            if (method.equals("GET") && path.equals(List.of("workers"))) { principal.require("ops:read"); send(exchange, 200, runtime.workers()); return; }
            if (method.equals("POST") && path.equals(List.of("workers", "register"))) {
                principal.require("worker:register"); var command = body(exchange, WorkerRequest.class);
                if (principal.actor().kind().equals("human")) throw new AccessDeniedException();
                send(exchange, 201, runtime.register(principal.actor().id(), command.kinds(), command.types(), seconds(command.lifetimeSeconds()))); return;
            }
            if (method.equals("POST") && path.equals(List.of("workers", "heartbeat"))) {
                principal.require("worker:register"); var command = body(exchange, WorkerRequest.class);
                send(exchange, 200, runtime.heartbeatWorker(principal.actor().id(), command.generation(), seconds(command.lifetimeSeconds()))); return;
            }
            if (method.equals("GET") && path.equals(List.of("schedules"))) {
                principal.require("workflow:read"); var parameters = query(exchange.getRequestURI().getRawQuery());
                UUID after = parameters.containsKey("after") ? UUID.fromString(parameters.get("after")) : null;
                send(exchange, 200, runtime.schedules(after, Integer.parseInt(parameters.getOrDefault("limit", "100")))); return;
            }
            if (method.equals("POST") && path.equals(List.of("schedules"))) {
                principal.require("schedule:write"); var command = body(exchange, ScheduleRequest.class);
                send(exchange, 201, runtime.schedule(command.definitionName(), command.cron(), command.zone(), command.at(), principal.actor())); return;
            }
            if (path.size() == 2 && path.getFirst().equals("schedules")) {
                if (method.equals("PUT")) {
                    principal.require("schedule:write"); var command = body(exchange, ScheduleUpdateRequest.class);
                    send(exchange, 200, runtime.updateSchedule(UUID.fromString(path.get(1)), Objects.requireNonNull(command.expectedVersion()), command.cron(), command.zone(), command.at(), Objects.requireNonNull(command.enabled()), principal.actor())); return;
                }
                if (method.equals("GET")) { principal.require("workflow:read"); send(exchange, 200, runtime.getSchedule(UUID.fromString(path.get(1)))); return; }
                if (method.equals("DELETE")) {
                    principal.require("schedule:write"); var command = body(exchange, VersionRequest.class);
                    send(exchange, 200, runtime.disableSchedule(UUID.fromString(path.get(1)), command.version())); return;
                }
            }
            send(exchange, 404, Map.of("error", "Unknown endpoint"));
        } catch (AuthenticationException failure) { exchange.getResponseHeaders().set("WWW-Authenticate", "Bearer"); send(exchange, 401, Map.of("error", "Authentication failed")); }
        catch (AccessDeniedException | TaskAccessDeniedException failure) { send(exchange, 403, Map.of("error", "Access denied")); }
        catch (NoSuchElementException failure) { send(exchange, 404, Map.of("error", "Resource not found")); }
        catch (IllegalArgumentException | NullPointerException failure) { send(exchange, 400, Map.of("error", "Invalid request")); }
        catch (SubmissionConflictException failure) { send(exchange, 409, Map.of("error", failure.getMessage())); }
        catch (ConcurrentModificationException | IllegalStateException failure) { send(exchange, 409, Map.of("error", "State changed or operation is not valid")); }
        catch (RepositoryException failure) { send(exchange, 503, Map.of("error", "Database unavailable")); }
        catch (RuntimeException failure) {
            System.getLogger(getClass().getName()).log(System.Logger.Level.ERROR, "HTTP request failed", failure); send(exchange, 500, Map.of("error", "Internal error"));
        } finally { if (acquired) requests.release(); exchange.close(); }
    }
    private <T> T body(HttpExchange exchange, Class<T> type) throws IOException {
        return Objects.requireNonNull(json.read(bodyText(exchange), type));
    }
    private DraftView draftView(WorkflowDraft draft) {
        return new DraftView(draft.id(), draft.name(), json.read(draft.definitionJson(), JsonNode.class),
                json.read(draft.editorJson(), JsonNode.class), draft.version(), draft.actor(), draft.updatedAt());
    }
    private String bodyText(HttpExchange exchange) throws IOException {
        var contentType = exchange.getRequestHeaders().getFirst("Content-Type");
        if (contentType == null || !contentType.toLowerCase(Locale.ROOT).startsWith("application/json")) throw new IllegalArgumentException("JSON body required");
        var bytes = exchange.getRequestBody().readNBytes(1024 * 1024 + 1);
        if (bytes.length > 1024 * 1024) throw new IllegalArgumentException("Request body exceeds 1 MiB");
        return new String(bytes, StandardCharsets.UTF_8);
    }
    private static Duration seconds(long value) { if (value < 1 || value > 604800) throw new IllegalArgumentException("Duration must be 1..604800 seconds"); return Duration.ofSeconds(value); }
    private static Map<String, String> query(String query) {
        var parameters = new HashMap<String, String>(); if (query == null) return parameters;
        for (var pair : query.split("&")) {
            var parts = pair.split("=", 2);
            String key = URLDecoder.decode(parts[0], StandardCharsets.UTF_8);
            if (parameters.putIfAbsent(key, parts.length > 1 ? URLDecoder.decode(parts[1], StandardCharsets.UTF_8) : "") != null) throw new IllegalArgumentException("Duplicate query parameter");
        }
        return parameters;
    }
    private static void verifyPeer(HttpExchange exchange, String subject) {
        try {
            var certificate = (X509Certificate) ((HttpsExchange) exchange).getSSLSession().getPeerCertificates()[0];
            certificate.checkValidity(); var names = certificate.getSubjectAlternativeNames();
            if (names == null || names.stream().noneMatch(name -> (name.getFirst().equals(2) || name.getFirst().equals(6)) && subject.equals(name.get(1)))) throw new AuthenticationException("mTLS identity does not match JWT subject");
        } catch (Exception failure) { throw new AuthenticationException("Client certificate required", failure); }
    }
    private void send(HttpExchange exchange, int status, Object body) throws IOException { raw(exchange, status, body == null ? "" : json.write(body), "application/json; charset=utf-8"); }
    private static void raw(HttpExchange exchange, int status, String body, String contentType) throws IOException {
        var bytes = body.getBytes(StandardCharsets.UTF_8); exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(status, status == 204 ? -1 : bytes.length);
        if (status != 204) exchange.getResponseBody().write(bytes);
    }
    @Override public void close() { server.stop(2); executor.close(); }
}
