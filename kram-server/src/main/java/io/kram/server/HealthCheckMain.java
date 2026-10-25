package io.kram.server;

import io.kram.server.configuration.Environment;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;

public final class HealthCheckMain {
    private HealthCheckMain() { }
    public static void main(String[] args) throws Exception {
        boolean insecure = Boolean.parseBoolean(Environment.value("KRAM_HTTP_INSECURE", "false"));
        var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3));
        if (!insecure) client.sslContext(Environment.tls("KRAM_TLS", true));
        var response = client.build().send(HttpRequest.newBuilder(URI.create((insecure ? "http" : "https") + "://localhost:"
                + Environment.integer("KRAM_PORT", 8443) + "/health/ready")).timeout(Duration.ofSeconds(5)).build(), HttpResponse.BodyHandlers.discarding());
        if (response.statusCode() != 200) throw new IllegalStateException("Kram is not ready");
    }
}
