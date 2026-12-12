package io.kram.server;

import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.*;
import io.kram.engine.domain.*;
import io.kram.engine.port.RepositoryException;
import io.kram.engine.port.in.RuntimeOperations;
import io.kram.engine.port.in.WorkflowOperations;
import io.kram.security.JwtAuthenticator;
import io.kram.server.http.KramHttpServer;
import io.kram.server.json.JsonCodec;
import org.junit.jupiter.api.Test;
import java.lang.reflect.Proxy;
import java.net.*;
import java.net.http.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

class HttpPortsTest {
    @Test void httpUsesOnlyInputPortsForRuntimeQueriesAndTaskCommands() throws Exception {
        var clock = Clock.systemUTC();
        var actor = new Actor("worker", "worker-1");
        var workflowId = UUID.randomUUID();
        var token = UUID.randomUUID();
        var schedule = new WorkflowSchedule(UUID.randomUUID(), "test", null, "UTC", clock.instant(), true, actor, 0);
        var healthy = new AtomicBoolean(true);
        var failure = new AtomicReference<RuntimeException>();
        var call = new AtomicReference<String>();
        var arguments = new AtomicReference<List<Object>>();
        var runtime = (RuntimeOperations) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{RuntimeOperations.class}, (proxy, method, args) -> {
            call.set(method.getName());
            arguments.set(args == null ? List.of() : Arrays.asList(args));
            if (failure.get() != null) throw failure.get();
            return switch (method.getName()) {
                case "healthy" -> healthy.get();
                case "activeWorkflows", "workflows", "schedules", "workers" -> List.of();
                case "getSchedule", "updateSchedule" -> schedule;
                case "claim" -> Optional.empty();
                case "start", "heartbeat", "complete", "fail" -> null;
                default -> throw new IllegalStateException("Unexpected runtime call: " + method);
            };
        });
        var workflows = (WorkflowOperations) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{WorkflowOperations.class}, (proxy, method, args) -> {
            throw new IllegalStateException("Runtime endpoints must use the runtime input port: " + method);
        });
        var key = new RSAKeyGenerator(2048).keyID("ports").generate();
        var authentication = new JwtAuthenticator(() -> new JWKSet(key.toPublicJWK()), Set::of, "test", "kram", clock);
        var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("ports").build(), new JWTClaimsSet.Builder()
                .issuer("test").audience("kram").subject(actor.id()).claim("actor_kind", actor.kind()).claim("scope", "kram:admin")
                .jwtID(UUID.randomUUID().toString()).issueTime(Date.from(clock.instant())).expirationTime(Date.from(clock.instant().plusSeconds(300))).build());
        jwt.sign(new RSASSASigner(key));
        try (var server = new KramHttpServer(new InetSocketAddress("127.0.0.1", 0), null, false, authentication, workflows, runtime, null, clock)) {
            server.start();
            var base = URI.create("http://127.0.0.1:" + server.port());
            var client = HttpClient.newHttpClient();
            String bearer = jwt.serialize();
            assertEquals(200, request(client, base, "GET", "/health/ready", null, null).statusCode());
            healthy.set(false);
            assertEquals(503, request(client, base, "GET", "/health/ready", null, null).statusCode());
            assertEquals(200, request(client, base, "GET", "/workflows?limit=7&after=" + workflowId, bearer, null).statusCode());
            assertEquals("activeWorkflows", call.get());
            assertEquals(List.of(workflowId, 7), arguments.get());
            assertEquals(200, request(client, base, "GET", "/workflows?includeTerminal=true&definition=order%20review&status=COMPLETED&limit=9", bearer, null).statusCode());
            assertEquals("workflows", call.get());
            assertEquals(Arrays.asList(null, 9, "order review", WorkflowStatus.COMPLETED), arguments.get());
            assertEquals(400, request(client, base, "GET", "/workflows?includeTerminal=true&status=UNKNOWN", bearer, null).statusCode());
            assertEquals(200, request(client, base, "GET", "/schedules?after=" + workflowId + "&limit=8", bearer, null).statusCode());
            assertEquals("schedules", call.get());
            assertEquals(List.of(workflowId, 8), arguments.get());
            assertEquals(200, request(client, base, "PUT", "/schedules/" + schedule.id(), bearer,
                    Map.of("expectedVersion", 3, "cron", "0 * * * *", "zone", "UTC", "enabled", true)).statusCode());
            assertEquals("updateSchedule", call.get());
            assertEquals(Arrays.asList(schedule.id(), 3L, "0 * * * *", "UTC", null, true, actor), arguments.get());
            assertEquals(200, request(client, base, "GET", "/workers", bearer, null).statusCode());
            assertEquals("workers", call.get());
            var response = request(client, base, "GET", "/schedules/" + schedule.id(), bearer, null);
            assertEquals(200, response.statusCode());
            assertEquals(schedule, new JsonCodec().read(response.body(), WorkflowSchedule.class));
            assertEquals(404, request(client, base, "GET", "/", bearer, null).statusCode());

            assertEquals(204, request(client, base, "POST", "/workflows/" + workflowId + "/claim", bearer, Map.of("generation", 3, "leaseSeconds", 30)).statusCode());
            assertEquals(List.of(workflowId, actor, 3L, Duration.ofSeconds(30)), arguments.get());
            for (String action : List.of("start", "heartbeat", "complete", "fail")) {
                assertEquals(204, request(client, base, "POST", "/workflows/" + workflowId + "/tasks/task/" + action, bearer,
                        Map.of("token", token, "generation", 3, "leaseSeconds", 30, "error", "failed")).statusCode());
                assertEquals(action, call.get());
                assertEquals(List.of(workflowId, "task", token, actor, 3L), arguments.get().subList(0, 5));
                if (action.equals("complete")) assertEquals(List.of(Map.of(), "default"), arguments.get().subList(5, 7));
                if (action.equals("heartbeat")) assertEquals(Duration.ofSeconds(30), arguments.get().get(5));
            }

            for (var error : List.of(new TaskAccessDeniedException(), new LeaseRejectedException("stale"), new RepositoryException("private database detail", null))) {
                failure.set(error);
                var denied = request(client, base, "POST", "/workflows/" + workflowId + "/tasks/task/start", bearer, Map.of("token", token));
                int expected = error instanceof TaskAccessDeniedException ? 403 : error instanceof LeaseRejectedException ? 409 : 503;
                assertEquals(expected, denied.statusCode());
                assertFalse(denied.body().contains("private database detail"));
            }
        }
    }

    private static HttpResponse<String> request(HttpClient client, URI base, String method, String path, String bearer, Object body) throws Exception {
        var request = HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(10)).header("Content-Type", "application/json");
        if (bearer != null) request.header("Authorization", "Bearer " + bearer);
        return client.send(request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(new JsonCodec().write(body))).build(), HttpResponse.BodyHandlers.ofString());
    }
}
