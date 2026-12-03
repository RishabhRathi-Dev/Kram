package io.kram.server.http;

import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Map;

/** Public, read-only API documentation. Only explicitly named classpath assets are exposed. */
final class SwaggerDocumentation {
    // Keep aligned with the pinned org.webjars:swagger-ui dependency in kram-server/pom.xml.
    private static final String WEBJAR = "/META-INF/resources/webjars/swagger-ui/5.36.0/";
    private static final Asset INDEX = new Asset("/swagger-ui/index.html", "text/html; charset=utf-8");
    private static final Map<String, Asset> ASSETS = Map.of(
            "/swagger-ui/", INDEX,
            "/swagger-ui/index.html", INDEX,
            "/swagger-ui/swagger-initializer.js", new Asset("/swagger-ui/swagger-initializer.js", "text/javascript; charset=utf-8"),
            "/swagger-ui/swagger-ui.css", new Asset(WEBJAR + "swagger-ui.css", "text/css; charset=utf-8"),
            "/swagger-ui/swagger-ui-bundle.js", new Asset(WEBJAR + "swagger-ui-bundle.js", "text/javascript; charset=utf-8"),
            "/openapi.json", new Asset("/openapi.json", "application/json; charset=utf-8"));

    private SwaggerDocumentation() { }

    static boolean serve(HttpExchange exchange) throws IOException {
        if (!exchange.getRequestMethod().equals("GET")) return false;
        String path = exchange.getRequestURI().getRawPath();
        if (path.equals("/swagger-ui") || path.equals("/swagger-ui.html")) {
            exchange.getResponseHeaders().set("Location", "/swagger-ui/");
            exchange.sendResponseHeaders(302, -1);
            return true;
        }
        var resource = ASSETS.get(path);
        if (resource == null) return false;
        try (var input = SwaggerDocumentation.class.getResourceAsStream(resource.classpath())) {
            if (input == null) throw new UncheckedIOException(new IOException("Missing API documentation resource: " + resource.classpath()));
            exchange.getResponseHeaders().set("Content-Type", resource.contentType());
            exchange.getResponseHeaders().set("Content-Security-Policy",
                    "default-src 'none'; script-src 'self'; style-src 'self' 'unsafe-inline'; "
                            + "img-src 'self' data:; font-src 'self'; connect-src 'self'; "
                            + "frame-ancestors 'none'; base-uri 'none'; form-action 'none'");
            exchange.getResponseHeaders().set("Referrer-Policy", "no-referrer");
            exchange.sendResponseHeaders(200, 0);
            input.transferTo(exchange.getResponseBody());
            return true;
        }
    }

    private record Asset(String classpath, String contentType) { }
}
