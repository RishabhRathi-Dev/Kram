package io.kram.broker.kafka;

import io.kram.broker.Message;
import org.apache.kafka.clients.admin.*;
import org.junit.jupiter.api.Test;
import java.net.ServerSocket;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

/** Starts a real single-node KRaft broker in a separate JVM, with isolated logs and random ports. */
class KafkaLiveIT {
    @Test void realBrokerRetainsAndRedeliversUntilAcknowledged() throws Exception {
        var directory = Files.createTempDirectory(Path.of("target"), "kafka-it-").toAbsolutePath();
        int port = port(), controller = port();
        var properties = new Properties();
        properties.putAll(Map.of("process.roles", "broker,controller", "node.id", "1", "listeners", "PLAINTEXT://127.0.0.1:" + port + ",CONTROLLER://127.0.0.1:" + controller,
                "advertised.listeners", "PLAINTEXT://127.0.0.1:" + port, "listener.security.protocol.map", "CONTROLLER:PLAINTEXT,PLAINTEXT:PLAINTEXT",
                "controller.quorum.voters", "1@127.0.0.1:" + controller, "controller.listener.names", "CONTROLLER", "log.dirs", directory.resolve("data").toString(),
                "offsets.topic.replication.factor", "1", "group.initial.rebalance.delay.ms", "0"));
        var config = directory.resolve("server.properties");
        try (var output = Files.newOutputStream(config)) { properties.store(output, "Isolated Kram integration broker"); }
        var java = Path.of(System.getProperty("java.home"), "bin", System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java").toString();
        String classpath = System.getProperty("java.class.path");
        var format = new ProcessBuilder(java, "-Xmx128m", "-cp", classpath, "kafka.tools.StorageTool", "format", "-t", org.apache.kafka.common.Uuid.randomUuid().toString(), "-c", config.toString())
                .redirectErrorStream(true).redirectOutput(directory.resolve("format.log").toFile()).start();
        assertTrue(format.waitFor(30, TimeUnit.SECONDS));
        assertEquals(0, format.exitValue(), () -> read(directory.resolve("format.log")));
        var process = new ProcessBuilder(java, "-Xms128m", "-Xmx256m", "-cp", classpath, "kafka.Kafka", config.toString())
                .redirectErrorStream(true).redirectOutput(directory.resolve("broker.log").toFile()).start();
        try {
            var options = new Properties(); options.put("bootstrap.servers", "127.0.0.1:" + port); options.put("default.api.timeout.ms", "5000"); options.put("request.timeout.ms", "2000");
            try (var admin = Admin.create(options)) {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30); boolean ready = false;
                while (!ready && System.nanoTime() < deadline) {
                    if (!process.isAlive()) fail(read(directory.resolve("broker.log")));
                    try { ready = !admin.describeCluster().nodes().get(2, TimeUnit.SECONDS).isEmpty(); } catch (Exception waiting) { Thread.sleep(100); }
                }
                assertTrue(ready, () -> read(directory.resolve("broker.log")));
                admin.createTopics(List.of(new NewTopic("kram-test", 1, (short) 1))).all().get(10, TimeUnit.SECONDS);
            }
            try (var broker = new KafkaBroker(options)) {
                var received = new CountDownLatch(1); var attempts = new java.util.concurrent.atomic.AtomicInteger(); var id = UUID.randomUUID();
                try (var subscription = broker.subscribe("kram-test", "test-group", delivery -> {
                    assertEquals(id, delivery.message().id());
                    if (attempts.incrementAndGet() == 1) delivery.nack(); else { delivery.ack(); received.countDown(); }
                })) {
                    broker.publish(new Message(id, "kram-test", "key", new byte[]{42}, Map.of()));
                    assertTrue(received.await(20, TimeUnit.SECONDS), () -> read(directory.resolve("broker.log")));
                    assertTrue(attempts.get() >= 2);
                }
            }
        } finally { process.destroy(); if (!process.waitFor(10, TimeUnit.SECONDS)) process.destroyForcibly().waitFor(10, TimeUnit.SECONDS); }
    }
    private static int port() throws Exception { try (var socket = new ServerSocket(0)) { return socket.getLocalPort(); } }
    private static String read(Path path) { try { return Files.readString(path); } catch (Exception failure) { return failure.toString(); } }
}
