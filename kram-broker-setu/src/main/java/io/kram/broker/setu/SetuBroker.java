package io.kram.broker.setu;

import io.kram.broker.*;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.*;

/** Setu's external framed TCP protocol. No dependency on its Java-26 broker internals. */
public final class SetuBroker implements MessagePublisher, MessageSubscriber, AutoCloseable {
    private final String host; private final int port; private final SSLContext tls; private final String member;
    private final AtomicInteger correlations = new AtomicInteger();
    private final Set<ConsumerHandle> subscriptions = ConcurrentHashMap.newKeySet();
    @FunctionalInterface private interface Body { void write(DataOutputStream out) throws IOException; }
    public SetuBroker(String host, int port, SSLContext tls, String member) {
        this.host = Objects.requireNonNull(host); this.port = port; this.tls = tls; this.member = Objects.requireNonNull(member);
    }
    private DataInputStream request(int command, Body body, int... allowedErrors) {
        int correlation = correlations.updateAndGet(i -> i == Integer.MAX_VALUE ? 1 : i + 1);
        try (Socket socket = tls == null ? new Socket() : tls.getSocketFactory().createSocket()) {
            socket.connect(new InetSocketAddress(host, port), 5000); socket.setSoTimeout(10000);
            if (socket instanceof SSLSocket secure) {
                var parameters = secure.getSSLParameters(); parameters.setEndpointIdentificationAlgorithm("HTTPS"); secure.setSSLParameters(parameters); secure.startHandshake();
            }
            var bytes = new ByteArrayOutputStream(); var output = new DataOutputStream(bytes);
            output.writeInt(0x53455455); output.writeByte(0); output.writeShort(command); output.writeInt(correlation);
            string(output, ""); string(output, ""); body.write(output);
            var wire = new DataOutputStream(socket.getOutputStream()); wire.writeInt(bytes.size()); bytes.writeTo(wire); wire.flush();
            var input = new DataInputStream(socket.getInputStream()); int size = input.readInt();
            if (size < 17 || size > 15 * 1024 * 1024) throw new IOException("Invalid Setu response frame size");
            var reply = input.readNBytes(size); if (reply.length != size) throw new EOFException("Truncated Setu response");
            var decoded = new DataInputStream(new ByteArrayInputStream(reply));
            if (decoded.readInt() != 0x53455455 || decoded.readByte() != 1 || decoded.readUnsignedShort() != command
                    || decoded.readInt() != correlation) throw new IOException("Unexpected Setu response header");
            int error = decoded.readUnsignedShort(); var reason = string(decoded);
            if (error != 0 && Arrays.stream(allowedErrors).noneMatch(value -> value == error)) throw new IOException("Setu rejected command " + command + " with error " + error + ": " + reason);
            return decoded;
        } catch (IOException failure) { throw new IllegalStateException("Setu request failed", failure); }
    }
    private void ensureTopic(String topic) { request(8, out -> { string(out, topic); out.writeInt(1); }, 12); }
    @Override public void publish(Message message) {
        ensureTopic(message.topic());
        request(1, out -> { string(out, message.topic()); out.writeInt(0); byte[] bytes = MessageCodec.encode(message); out.writeInt(bytes.length); out.write(bytes); });
    }
    @Override public ConsumerHandle subscribe(String topic, String group, java.util.function.Consumer<Delivery> handler) {
        String memberId = member + "/" + topic + "/" + group;
        var running = new AtomicBoolean(true);
        var thread = Thread.ofVirtual().unstarted(() -> {
            while (running.get()) {
                try {
                    ensureTopic(topic);
                    request(4, out -> { string(out, group); string(out, topic); string(out, memberId); });
                    long offset = request(10, out -> { string(out, group); string(out, topic); out.writeInt(0); out.writeLong(0); string(out, memberId); }).readLong();
                    while (running.get()) {
                        long fetchOffset = offset;
                        var reply = request(2, out -> { string(out, topic); out.writeInt(0); out.writeLong(fetchOffset); out.writeInt(8 * 1024 * 1024);
                            string(out, group); string(out, memberId); out.writeInt(250); });
                        int count = reply.readInt(); if (count < 0 || count > 10000) throw new IOException("Invalid Setu record count");
                        for (int i = 0; i < count && running.get(); i++) {
                            long recordOffset = reply.readLong(); int length = reply.readInt();
                            if (length < 0 || length > reply.available()) throw new IOException("Invalid Setu record length");
                            var message = MessageCodec.decode(reply.readNBytes(length));
                            if (!topic.equals(message.topic())) throw new IOException("Envelope topic mismatch");
                            var acknowledged = new AtomicBoolean();
                            handler.accept(new Delivery() {
                                @Override public Message message() { return message; }
                                @Override public void ack() { acknowledged.set(true); }
                                @Override public void nack() { acknowledged.set(false); }
                            });
                            if (!acknowledged.get()) break;
                            long next = recordOffset + 1;
                            request(3, out -> { string(out, group); string(out, topic); out.writeInt(0); out.writeLong(next); string(out, memberId); });
                            offset = next;
                        }
                    }
                } catch (RuntimeException | IOException failure) {
                    if (running.get()) System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING, "Setu subscription will reconnect", failure);
                    try { Thread.sleep(500); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); break; }
                }
            }
            try { request(5, out -> { string(out, group); string(out, memberId); }); } catch (RuntimeException ignored) { /* membership expires on disconnection */ }
        });
        ConsumerHandle handle = () -> {
            running.set(false); thread.interrupt();
            try { thread.join(Duration.ofSeconds(12)); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        };
        subscriptions.add(handle); thread.start(); return handle;
    }
    private static void string(DataOutputStream out, String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8); if (bytes.length > 4096) throw new IOException("Setu string too long"); out.writeInt(bytes.length); out.write(bytes);
    }
    private static String string(DataInputStream input) throws IOException {
        int length = input.readInt(); if (length < 0 || length > 4096 || length > input.available()) throw new IOException("Invalid Setu string length");
        return new String(input.readNBytes(length), StandardCharsets.UTF_8);
    }
    @Override public void close() { subscriptions.forEach(ConsumerHandle::close); }
}
