package io.kram.server.configuration;

import java.net.URI;
import java.util.Arrays;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/** Public client configuration. Never contains a client secret or an access token. */
public record Auth0Config(boolean enabled, String issuer, String clientId, String desktopClientId,
                          String audience, String scopes, String authorizationEndpoint,
                          String tokenEndpoint, String logoutEndpoint) {
    public static final String DEFAULT_SCOPES = "openid definition:write workflow:read workflow:write audit:read ops:read schedule:write task:claim task:act";

    public Auth0Config {
        Objects.requireNonNull(issuer); Objects.requireNonNull(clientId); Objects.requireNonNull(desktopClientId);
        Objects.requireNonNull(audience); Objects.requireNonNull(scopes);
        Objects.requireNonNull(authorizationEndpoint); Objects.requireNonNull(tokenEndpoint); Objects.requireNonNull(logoutEndpoint);
        if (enabled) {
            if (!issuer.equals(issuer(issuer)) || clientId.isBlank() || audience.isBlank()) throw new IllegalArgumentException("Auth0 issuer, client ID and audience are required");
            if (!authorizationEndpoint.equals(issuer + "authorize") || !tokenEndpoint.equals(issuer + "oauth/token")
                    || !logoutEndpoint.equals(issuer + "v2/logout")) throw new IllegalArgumentException("Auth0 endpoints must belong to the configured issuer");
            if (!scopes.equals(scopes(scopes))) throw new IllegalArgumentException("Invalid Auth0 scopes");
        } else if (!issuer.isEmpty() || !clientId.isEmpty() || !desktopClientId.isEmpty() || !audience.isEmpty()
                || !scopes.isEmpty() || !authorizationEndpoint.isEmpty() || !tokenEndpoint.isEmpty() || !logoutEndpoint.isEmpty()) {
            throw new IllegalArgumentException("Disabled Auth0 configuration must be empty");
        }
    }

    public static Auth0Config disabled() { return new Auth0Config(false, "", "", "", "", "", "", "", ""); }

    public static Auth0Config from(Map<String, String> environment) {
        String domain = environment.getOrDefault("KRAM_AUTH0_DOMAIN", "").strip();
        if (domain.isEmpty()) {
            if (environment.entrySet().stream().anyMatch(entry -> entry.getKey().startsWith("KRAM_AUTH0_") && !entry.getValue().isBlank())) {
                throw new IllegalArgumentException("KRAM_AUTH0_DOMAIN is required when Auth0 settings are provided");
            }
            return disabled();
        }
        String issuer = issuer(domain);
        return new Auth0Config(true, issuer, required(environment, "KRAM_AUTH0_CLIENT_ID"),
                environment.getOrDefault("KRAM_AUTH0_DESKTOP_CLIENT_ID", "").strip(), required(environment, "KRAM_AUTH0_AUDIENCE"),
                scopes(environment.getOrDefault("KRAM_AUTH0_SCOPES", DEFAULT_SCOPES)),
                issuer + "authorize", issuer + "oauth/token", issuer + "v2/logout");
    }

    public String origin() { return enabled ? issuer.substring(0, issuer.length() - 1) : ""; }
    public URI jwksUri() { if (!enabled) throw new IllegalStateException("Auth0 is disabled"); return URI.create(issuer + ".well-known/jwks.json"); }

    private static String issuer(String domain) {
        var uri = URI.create(domain.contains("://") ? domain : "https://" + domain);
        if (!"https".equals(uri.getScheme()) || uri.getHost() == null || uri.getHost().isBlank()
                || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null
                || uri.getPort() != -1 && uri.getPort() != 443 || !uri.getPath().isEmpty() && !uri.getPath().equals("/")) {
            throw new IllegalArgumentException("Auth0 domain must be an HTTPS host without credentials, path, query or fragment");
        }
        return "https://" + uri.getHost().toLowerCase(java.util.Locale.ROOT) + "/";
    }

    private static String scopes(String value) {
        var scopes = Arrays.stream(value.strip().split("\\s+")).filter(scope -> !scope.isBlank()).distinct().toList();
        if (scopes.isEmpty() || !scopes.contains("openid") || scopes.contains("offline_access")
                || scopes.stream().anyMatch(scope -> !scope.matches("[A-Za-z0-9:._/-]+"))) {
            throw new IllegalArgumentException("Auth0 scopes must include openid and must not request offline_access");
        }
        return scopes.stream().collect(Collectors.joining(" "));
    }

    private static String required(Map<String, String> environment, String name) {
        var value = environment.getOrDefault(name, "").strip();
        if (value.isEmpty()) throw new IllegalArgumentException("Missing environment variable: " + name);
        return value;
    }
}
