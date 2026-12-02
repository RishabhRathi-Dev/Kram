package io.kram.broker;

import org.junit.jupiter.api.Test;
import java.io.*;
import java.nio.ByteBuffer;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class MessageCodecTest {
    @Test void envelopeRoundTripPreservesAllFieldsAndUtf8() {
        var expected = new Message(UUID.randomUUID(), "tasks/नमस्ते", "clé", new byte[]{0, -1, 42}, Map.of("trace", "値"));
        var actual = MessageCodec.decode(MessageCodec.encode(expected));
        assertEquals(expected.id(), actual.id());
        assertEquals(expected.topic(), actual.topic());
        assertEquals(expected.key(), actual.key());
        assertEquals(expected.headers(), actual.headers());
        assertArrayEquals(expected.payload(), actual.payload());
    }

    @Test void everyTruncatedEnvelopeAndTrailingDataAreRejected() {
        var encoded = MessageCodec.encode(new Message(UUID.randomUUID(), "tasks", "key", new byte[]{1, 2}, Map.of("a", "b")));
        for (int length = 0; length < encoded.length; length++) {
            var truncated = Arrays.copyOf(encoded, length);
            assertThrows(IllegalArgumentException.class, () -> MessageCodec.decode(truncated), "Truncated at " + length);
        }
        assertThrows(IllegalArgumentException.class, () -> MessageCodec.decode(Arrays.copyOf(encoded, encoded.length + 1)));
        ByteBuffer.wrap(encoded).putInt(0, 2);
        assertThrows(IllegalArgumentException.class, () -> MessageCodec.decode(encoded));
    }

    @Test void malformedStringHeaderAndPayloadLengthsAreRejected() throws Exception {
        for (int length : new int[]{-1, 65537, Integer.MAX_VALUE}) {
            var encoded = MessageCodec.encode(new Message(UUID.randomUUID(), "tasks", "key", new byte[0], Map.of()));
            ByteBuffer.wrap(encoded).putInt(20, length); // Version + UUID, followed by topic byte length.
            assertThrows(IllegalArgumentException.class, () -> MessageCodec.decode(encoded));
        }
        for (int count : new int[]{-1, 101}) assertThrows(IllegalArgumentException.class, () -> MessageCodec.decode(envelope(count, 0)));
        assertThrows(IllegalArgumentException.class, () -> MessageCodec.decode(envelope(0, -1)));
        assertThrows(IllegalArgumentException.class, () -> MessageCodec.decode(envelope(0, 1)));
        assertThrows(IllegalArgumentException.class, () -> MessageCodec.decode(envelope(2, 0)));
    }

    @Test void headerCountAndUtf8ByteBoundsAreEnforced() {
        var headers = new HashMap<String, String>();
        for (int i = 0; i < 100; i++) headers.put("header-" + i, "value");
        var message = new Message(UUID.randomUUID(), "é".repeat(32768), "", new byte[0], headers);
        assertEquals(100, MessageCodec.decode(MessageCodec.encode(message)).headers().size());
        headers.put("extra", "value");
        assertThrows(IllegalArgumentException.class, () -> MessageCodec.encode(new Message(message.id(), "tasks", "", new byte[0], headers)));
        assertThrows(UncheckedIOException.class, () -> MessageCodec.encode(new Message(message.id(), "é".repeat(32769), "", new byte[0], Map.of())));
    }

    @Test void totalEnvelopeSizeIsBoundedInBothDirections() {
        int maximum = 8 * 1024 * 1024;
        assertThrows(IllegalArgumentException.class, () -> MessageCodec.decode(new byte[maximum + 1]));
        assertThrows(IllegalArgumentException.class, () -> MessageCodec.encode(new Message(UUID.randomUUID(), "tasks", "", new byte[maximum], Map.of())));
    }

    private static byte[] envelope(int headers, int payloadLength) throws IOException {
        var bytes = new ByteArrayOutputStream();
        var output = new DataOutputStream(bytes);
        output.writeInt(1);
        output.writeLong(0); output.writeLong(1);
        output.writeInt(5); output.writeBytes("tasks");
        output.writeInt(0);
        output.writeInt(headers);
        if (headers == 2) { // Duplicate wire keys cannot be represented by a Java Map.
            for (int i = 0; i < 2; i++) { output.writeInt(1); output.writeByte('a'); output.writeInt(1); output.writeByte('b'); }
        }
        output.writeInt(payloadLength);
        return bytes.toByteArray();
    }
}
