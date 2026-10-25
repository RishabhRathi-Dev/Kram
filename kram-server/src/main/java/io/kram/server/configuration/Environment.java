package io.kram.server.configuration;

import io.kram.broker.*;
import io.kram.broker.kafka.KafkaBroker;
import io.kram.broker.setu.SetuBroker;
import io.kram.security.TlsContexts;
import javax.net.ssl.SSLContext;
import java.nio.file.*;
import java.util.*;

public final class Environment {
    private Environment() { }
    public static String value(String name, String fallback) { return System.getenv().getOrDefault(name, fallback); }
    public static String required(String name) { var value = System.getenv(name); if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing environment variable: " + name); return value; }
    public static int integer(String name, int fallback) { return Integer.parseInt(value(name, Integer.toString(fallback))); }
    public static Path optionalPath(String name) { var value = System.getenv(name); return value == null || value.isBlank() ? null : Path.of(value); }
    public static SSLContext tls(String prefix, boolean requireKey) {
        var keys = optionalPath(prefix + "_KEYSTORE"); var trust = optionalPath(prefix + "_TRUSTSTORE");
        if (requireKey && keys == null) throw new IllegalArgumentException(prefix + "_KEYSTORE is required");
        if (keys == null && trust == null) return null;
        return TlsContexts.load(keys, keys == null ? null : secret(prefix + "_KEY_PASSWORD").toCharArray(),
                trust, trust == null ? null : secret(prefix + "_TRUST_PASSWORD").toCharArray());
    }
    public static String secret(String name) {
        var file = optionalPath(name + "_FILE");
        if (file == null) return required(name);
        try { return Files.readString(file).strip(); } catch (java.io.IOException failure) { throw new IllegalArgumentException("Cannot read secret file for " + name, failure); }
    }
    public static Broker broker(String member) {
        return switch (value("KRAM_BROKER", "setu")) {
            case "setu" -> {
                var broker = new SetuBroker(value("KRAM_SETU_HOST", "127.0.0.1"), integer("KRAM_SETU_PORT", 9092), tls("KRAM_BROKER_TLS", false), member);
                yield new Broker(broker, broker, broker);
            }
            case "kafka" -> {
                var properties = new Properties(); var config = optionalPath("KRAM_KAFKA_PROPERTIES");
                if (config != null) try (var input = Files.newInputStream(config)) { properties.load(input); }
                catch (java.io.IOException failure) { throw new IllegalArgumentException("Cannot read Kafka configuration", failure); }
                properties.put("bootstrap.servers", required("KRAM_KAFKA_BOOTSTRAP"));
                var broker = new KafkaBroker(properties); yield new Broker(broker, broker, broker);
            }
            case "none" -> new Broker(message -> { /* explicit polling transport */ }, null, () -> { });
            default -> throw new IllegalArgumentException("KRAM_BROKER must be setu, kafka or none");
        };
    }
    public record Broker(MessagePublisher publisher, MessageSubscriber subscriber, AutoCloseable resource) implements AutoCloseable {
        @Override public void close() { try { resource.close(); } catch (Exception failure) { throw new IllegalStateException("Cannot close broker", failure); } }
    }
}
