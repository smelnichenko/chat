package io.schnappy.chat.kafka;

import com.fasterxml.jackson.annotation.JsonFormat;

import java.time.Instant;
import java.util.UUID;

public record EventEnvelope(
    UUID id,
    String type,
    int version,
    // text, as the REST API writes a time: Kafka's JSON mapper writes seconds since 1970 unless told
    @JsonFormat(shape = JsonFormat.Shape.STRING) Instant ts,
    String service,
    String subject,
    String actor,
    Object payload
) {

    public static EventEnvelope of(String type, String subject, String actor, Object payload) {
        return new EventEnvelope(
            UUID.randomUUID(),
            type,
            1,
            Instant.now(),
            "chat",
            subject,
            actor,
            payload
        );
    }
}
