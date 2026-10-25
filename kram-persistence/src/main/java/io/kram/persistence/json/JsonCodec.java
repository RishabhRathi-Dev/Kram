package io.kram.persistence.json;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

/** Explicit record types only; polymorphic class-name deserialization is never enabled. */
public final class JsonCodec {
    private final JsonMapper mapper = JsonMapper.builder().addModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
            .enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    public String write(Object value) {
        try { return mapper.writeValueAsString(value); }
        catch (java.io.IOException failure) { throw new IllegalArgumentException("Cannot encode JSON", failure); }
    }
    public <T> T read(String value, Class<T> type) {
        try { return mapper.readValue(value, type); }
        catch (java.io.IOException failure) { throw new IllegalArgumentException("Invalid JSON for " + type.getSimpleName(), failure); }
    }
}
