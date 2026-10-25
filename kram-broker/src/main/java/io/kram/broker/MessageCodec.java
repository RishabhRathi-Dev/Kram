package io.kram.broker;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.UUID;

/** Versioned envelope shared by concrete transports; bounded decoding of untrusted bytes. */
public final class MessageCodec {
    private static final int MAX = 8 * 1024 * 1024;
    private MessageCodec() { }
    public static byte[] encode(Message message) {
        if (message.headers().size() > 100) throw new IllegalArgumentException("Too many headers");
        try {
            var bytes = new ByteArrayOutputStream(); var output = new DataOutputStream(bytes);
            output.writeInt(1); output.writeLong(message.id().getMostSignificantBits()); output.writeLong(message.id().getLeastSignificantBits());
            string(output, message.topic()); string(output, message.key());
            output.writeInt(message.headers().size());
            for (var header : message.headers().entrySet()) { string(output, header.getKey()); string(output, header.getValue()); }
            output.writeInt(message.payload().length); output.write(message.payload());
            if (bytes.size() > MAX) throw new IllegalArgumentException("Message too large");
            return bytes.toByteArray();
        } catch (IOException impossible) { throw new UncheckedIOException(impossible); }
    }
    public static Message decode(byte[] bytes) {
        if (bytes.length > MAX) throw new IllegalArgumentException("Message too large");
        try {
            var input = new DataInputStream(new ByteArrayInputStream(bytes));
            if (input.readInt() != 1) throw new IOException("Unsupported envelope version");
            var id = new UUID(input.readLong(), input.readLong()); var topic = string(input); var key = string(input);
            int count = input.readInt(); if (count < 0 || count > 100) throw new IOException("Invalid header count");
            var headers = new HashMap<String, String>();
            for (int i = 0; i < count; i++) if (headers.put(string(input), string(input)) != null) throw new IOException("Duplicate header");
            int length = input.readInt(); if (length < 0 || length > input.available()) throw new IOException("Invalid payload length");
            var payload = input.readNBytes(length);
            if (input.available() != 0) throw new IOException("Trailing envelope data");
            return new Message(id, topic, key, payload, headers);
        } catch (IOException failure) { throw new IllegalArgumentException("Invalid broker envelope", failure); }
    }
    private static void string(DataOutputStream out, String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > 65536) throw new IOException("String too long");
        out.writeInt(bytes.length); out.write(bytes);
    }
    private static String string(DataInputStream input) throws IOException {
        int length = input.readInt();
        if (length < 0 || length > 65536 || length > input.available()) throw new IOException("Invalid string length");
        return new String(input.readNBytes(length), StandardCharsets.UTF_8);
    }
}
