package org.example.common.message;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.UUID;

/**
 * Every JMS message. See docs/contracts.md section 1.
 * term: leader term (coordinator messages). Workers send 0.
 */
public record Envelope(
        String messageId,
        MessageType type,
        String workerId,
        Long taskId,
        int attempt,
        long term,
        Instant timestamp,
        JsonNode payload) {

    /** Build an envelope around a payload object. */
    public static Envelope of(MessageType type, String workerId, Long taskId,
                              int attempt, long term, Object payload) {
        return new Envelope(
                UUID.randomUUID().toString(),
                type,
                workerId,
                taskId,
                attempt,
                term,
                Instant.now(),
                Json.MAPPER.valueToTree(payload));
    }

    /** Read the payload as the class that matches this message's type. */
    public Object typedPayload() {
        return payloadAs(type.payloadClass());
    }

    public <T> T payloadAs(Class<T> clazz) {
        try {
            return Json.MAPPER.treeToValue(payload, clazz);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Bad payload for " + type, e);
        }
    }

    public String toJson() {
        try {
            return Json.MAPPER.writeValueAsString(this);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot serialize envelope", e);
        }
    }

    public static Envelope fromJson(String json) {
        try {
            return Json.MAPPER.readValue(json, Envelope.class);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Bad envelope JSON", e);
        }
    }
}
