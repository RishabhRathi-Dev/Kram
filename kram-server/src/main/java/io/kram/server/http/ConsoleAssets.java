package io.kram.server.http;

import com.sun.net.httpserver.HttpExchange;
import io.kram.server.configuration.Auth0Config;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.Map;
import java.util.regex.Pattern;

/** Same-origin designer assets. Resource lookup is confined to flat, built console files. */
final class ConsoleAssets {
    private static final Map<String, String> TYPES = Map.of(
            "html", "text/html; charset=utf-8", "js", "text/javascript; charset=utf-8",
            "css", "text/css; charset=utf-8", "wasm", "application/wasm",
            "svg", "image/svg+xml", "png", "image/png", "ico", "image/x-icon");
    private static final Pattern FILE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]*(?:\\.[A-Za-z0-9_-]+)*");
    private static final Pattern SCRIPTS = Pattern.compile("<script\\b[^>]*>(.*?)</script\\s*>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    private ConsoleAssets() { }

    static boolean serve(HttpExchange exchange) throws IOException {
        return serve(exchange, Auth0Config.disabled());
    }
    static boolean serve(HttpExchange exchange, Auth0Config auth0) throws IOException {
        String path = exchange.getRequestURI().getRawPath();
        if (!path.equals("/console") && !path.startsWith("/console/")) return false;
        if (!exchange.getRequestMethod().equals("GET") && !exchange.getRequestMethod().equals("HEAD")) {
            exchange.getResponseHeaders().set("Allow", "GET, HEAD");
            exchange.sendResponseHeaders(405, -1);
            return true;
        }
        if (path.equals("/console")) {
            exchange.getResponseHeaders().set("Location", "/console/");
            exchange.sendResponseHeaders(302, -1);
            return true;
        }
        String file = path.substring("/console/".length());
        if (file.isEmpty()) file = "index.html";
        String extension = file.substring(file.lastIndexOf('.') + 1);
        String contentType = TYPES.get(extension);
        if (!FILE.matcher(file).matches() || contentType == null) {
            exchange.sendResponseHeaders(404, -1);
            return true;
        }
        try (var input = ConsoleAssets.class.getResourceAsStream("/console/" + file)) {
            if (input == null) {
                exchange.sendResponseHeaders(404, -1);
                return true;
            }
            byte[] bytes = input.readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", contentType);
            exchange.getResponseHeaders().set("Content-Security-Policy", contentSecurityPolicy(
                    extension.equals("html") ? new String(bytes, StandardCharsets.UTF_8) : "", auth0));
            exchange.getResponseHeaders().set("Referrer-Policy", "no-referrer");
            if (exchange.getRequestMethod().equals("HEAD")) {
                exchange.getResponseHeaders().set("Content-Length", Integer.toString(bytes.length));
                exchange.sendResponseHeaders(200, -1);
            } else {
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
            return true;
        }
    }

    // Trunk emits an inline module loader. Authorize only those exact trusted build bytes.
    static String contentSecurityPolicy(String html) {
        return contentSecurityPolicy(html, Auth0Config.disabled());
    }
    static String contentSecurityPolicy(String html, Auth0Config auth0) {
        var scripts = new StringBuilder("script-src 'self' 'wasm-unsafe-eval'");
        var matcher = SCRIPTS.matcher(html);
        while (matcher.find()) {
            String body = matcher.group(1).replace("\r\n", "\n").replace('\r', '\n');
            if (!body.isBlank()) {
                try {
                    byte[] digest = MessageDigest.getInstance("SHA-256").digest(body.getBytes(StandardCharsets.UTF_8));
                    scripts.append(" 'sha256-").append(Base64.getEncoder().encodeToString(digest)).append("'");
                } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
            }
        }
        return "default-src 'none'; " + scripts + "; style-src 'self' 'unsafe-inline'; "
                + "img-src 'self' data:; font-src 'self'; connect-src 'self'" + (auth0.enabled() ? " " + auth0.origin() : "") + "; "
                + "frame-ancestors 'none'; base-uri 'self'; form-action 'none'; object-src 'none'";
    }
}
