package io.kram.server;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.Test;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import com.fasterxml.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

class OfflineRuntimeIT {
    @Test void localRuntimeAuthenticatesExecutesAndRetainsWorkAcrossRestart() throws Exception {
        try (var postgres = EmbeddedPostgres.builder().setPort(0).start(); var client = HttpClient.newHttpClient()) {
            String id;
            String previousToken;
            try (var runtime = KramOfflineMain.start(postgres.getPostgresDatabase())) {
                previousToken = runtime.operatorToken();
                var base = URI.create("http://127.0.0.1:" + runtime.port());
                assertEquals(401, client.send(HttpRequest.newBuilder(base.resolve("/workflows")).build(), HttpResponse.BodyHandlers.ofString()).statusCode());
                var definition = """
                        {"name":"offline-test","revision":1,"concurrencyLimit":2,"tasks":[
                        {"id":"work","type":"echo","kind":"machine","dependencies":[],"input":{"value":"durable"},"timeout":"PT1M",
                         "retryPolicy":{"maxAttempts":1,"initialDelay":"PT0S","multiplier":1,"maxDelay":"PT0S"},"priority":0}]}
                        """;
                var created = client.send(HttpRequest.newBuilder(base.resolve("/workflows")).header("Authorization", "Bearer " + previousToken)
                        .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(definition)).build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(201, created.statusCode(), created.body());
                id = JsonMapper.builder().build().readTree(created.body()).path("id").asText();
                long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
                String status = "";
                while (System.nanoTime() < deadline && !status.equals("COMPLETED")) {
                    var response = client.send(HttpRequest.newBuilder(base.resolve("/workflows/" + id)).header("Authorization", "Bearer " + previousToken).build(), HttpResponse.BodyHandlers.ofString());
                    status = JsonMapper.builder().build().readTree(response.body()).path("status").asText();
                    if (!status.equals("COMPLETED")) Thread.sleep(50);
                }
                assertEquals("COMPLETED", status);
            }
            try (var restarted = KramOfflineMain.start(postgres.getPostgresDatabase())) {
                var base = URI.create("http://127.0.0.1:" + restarted.port());
                var request = HttpRequest.newBuilder(base.resolve("/workflows/" + id));
                assertEquals(401, client.send(request.header("Authorization", "Bearer " + previousToken).build(), HttpResponse.BodyHandlers.ofString()).statusCode());
                var response = client.send(HttpRequest.newBuilder(base.resolve("/workflows/" + id)).header("Authorization", "Bearer " + restarted.operatorToken()).build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(200, response.statusCode());
                assertEquals("COMPLETED", JsonMapper.builder().build().readTree(response.body()).path("status").asText());
            }
        }
    }
}
