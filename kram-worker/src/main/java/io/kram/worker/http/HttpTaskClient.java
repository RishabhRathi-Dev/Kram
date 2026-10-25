package io.kram.worker.http;

import io.kram.engine.domain.*;
import io.kram.engine.port.in.*;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.net.*;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.function.Supplier;

/** Remote task adapter. Bearer tokens may be reread from a rotated secret file for every request. */
public final class HttpTaskClient implements TaskOperations {
    private final URI base; private final String workerId; private final Supplier<String> token; private final HttpClient client;
    private final JsonMapper json = JsonMapper.builder().addModule(new JavaTimeModule()).build();
    private volatile WorkerRegistration registration;
    public HttpTaskClient(URI base, String workerId, Supplier<String> token, HttpClient client) {
        if (!base.getScheme().equals("https") && !(base.getScheme().equals("http") && (base.getHost().equals("127.0.0.1") || base.getHost().equals("localhost")))) throw new IllegalArgumentException("HTTPS required for remote workers");
        this.base = base; this.workerId = workerId; this.token = token; this.client = client;
    }
    private String request(String method, String path, Object body) {
        try {
            var request = HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(20)).header("Authorization", "Bearer " + token.get().strip());
            request.header("Content-Type", "application/json");
            request.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
            var response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 409) throw new LeaseRejectedException("Remote task or worker lease is stale");
            if (response.statusCode() < 200 || response.statusCode() >= 300) throw new IllegalStateException("Kram HTTP status " + response.statusCode());
            return response.body();
        } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new IllegalStateException("HTTP request interrupted", interrupted); }
        catch (java.io.IOException failure) { throw new IllegalStateException("Kram HTTP request failed", failure); }
    }
    private <T> T decode(String value, Class<T> type) {
        try { return json.readValue(value, type); } catch (java.io.IOException failure) { throw new IllegalArgumentException("Invalid server response", failure); }
    }
    public WorkerRegistration register(Set<String> types, Duration lifetime) {
        registration = decode(request("POST", "/workers/register", Map.of("kinds", Set.of("machine"), "types", types, "lifetimeSeconds", lifetime.toSeconds())), WorkerRegistration.class);
        if (!registration.id().equals(workerId)) throw new IllegalStateException("JWT subject does not match worker id");
        return registration;
    }
    public void heartbeatWorker(Duration lifetime) {
        registration = decode(request("POST", "/workers/heartbeat", Map.of("generation", registration.generation(), "lifetimeSeconds", lifetime.toSeconds())), WorkerRegistration.class);
    }
    public List<UUID> active(UUID after) {
        var response = request("GET", "/workflows?limit=100" + (after == null ? "" : "&after=" + after), null);
        try {
            var values = new ArrayList<UUID>();
            for (var node : json.readTree(response)) values.add(UUID.fromString(node.get("id").asText())); return List.copyOf(values);
        } catch (java.io.IOException failure) { throw new IllegalArgumentException("Invalid workflow list", failure); }
    }
    @Override public Optional<TaskAssignment> claim(UUID id, String worker, Duration lease) {
        if (!workerId.equals(worker)) throw new IllegalArgumentException("Worker identity mismatch");
        String response = request("POST", "/workflows/" + id + "/claim", Map.of("generation", registration.generation(), "leaseSeconds", lease.toSeconds()));
        return response.isBlank() ? Optional.empty() : Optional.of(decode(response, TaskAssignment.class));
    }
    private String path(UUID id, String task, String action) { return "/workflows/" + id + "/tasks/" + URLEncoder.encode(task, java.nio.charset.StandardCharsets.UTF_8).replace("+", "%20") + "/" + action; }
    private Map<String, Object> command(UUID token) { var body = new HashMap<String, Object>(); body.put("token", token); body.put("generation", registration.generation()); return body; }
    @Override public void start(UUID id, String task, UUID token) { request("POST", path(id, task, "start"), command(token)); }
    @Override public void heartbeat(UUID id, String task, UUID token, Duration lease) { var body = command(token); body.put("leaseSeconds", lease.toSeconds()); request("POST", path(id, task, "heartbeat"), body); }
    @Override public void complete(UUID id, String task, UUID token, Map<String, String> output, String outcome) {
        var body = command(token); body.put("output", output); body.put("outcome", outcome);
        // A lost completion reply is safely retried with the same receipt. Claims are never retried blindly.
        RuntimeException last = null;
        for (int i = 0; i < 3; i++) try { request("POST", path(id, task, "complete"), body); return; }
        catch (LeaseRejectedException fenced) { throw fenced; }
        catch (RuntimeException failure) { last = failure; }
        throw last;
    }
    @Override public void fail(UUID id, String task, UUID token, String error) { var body = command(token); body.put("error", error); request("POST", path(id, task, "fail"), body); }
}
