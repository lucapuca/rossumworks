package com.meterian.factory.agent.codex;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.meterian.factory.agent.codex.CodexRunReport.Status;
import com.meterian.factory.agent.codex.CodexRunReport.Usage;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;

final class CodexEvents {

    private static final int MAXIMUM_EVENT_BYTES = 4 * 1024 * 1024;
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    private final Optional<UUID> expectedThreadId;
    private volatile Optional<UUID> threadId = Optional.empty();
    private volatile Optional<Usage> usage = Optional.empty();
    private Status terminal;
    private boolean malformed;
    private boolean output;

    CodexEvents(Optional<UUID> expectedThreadId) {
        this.expectedThreadId = expectedThreadId;
    }

    void read(InputStream stream) throws IOException {
        try (InputStream input = new BufferedInputStream(stream)) {
            ByteArrayOutputStream line = new ByteArrayOutputStream();
            boolean oversized = false;
            int nextByte;
            while ((nextByte = input.read()) != -1) {
                if (nextByte == '\n') {
                    acceptLine(line, oversized);
                    line.reset();
                    oversized = false;
                } else if (line.size() < MAXIMUM_EVENT_BYTES) {
                    line.write(nextByte);
                } else {
                    oversized = true;
                }
            }
            acceptLine(line, oversized);
        }
    }

    Optional<UUID> threadId() {
        return threadId;
    }

    Optional<Usage> usage() {
        return usage;
    }

    Optional<Status> failure() {
        if (malformed) {
            return Optional.of(Status.MALFORMED_OUTPUT);
        }
        return Optional.ofNullable(terminal).filter(Status.TURN_FAILED::equals);
    }

    boolean hasOutput() {
        return output;
    }

    boolean hasTerminal() {
        return terminal != null && !malformed && threadId.isPresent();
    }

    boolean completed() {
        return terminal == Status.SUCCESS && threadId.isPresent();
    }

    private void acceptLine(ByteArrayOutputStream line, boolean oversized) {
        output |= oversized || line.size() > 0;
        if (oversized) {
            malformed = true;
        } else if (line.size() > 0) {
            try {
                acceptEvent(JSON.readTree(line.toByteArray()));
            } catch (IOException | IllegalArgumentException exception) {
                malformed = true;
            }
        }
    }

    private void acceptEvent(JsonNode event) {
        if (event == null || !event.isObject() || !event.path("type").isTextual()
                || event.path("type").textValue().isBlank()) {
            malformed = true;
            return;
        }
        switch (event.path("type").textValue()) {
            case "thread.started" -> acceptThread(event.path("thread_id"));
            case "turn.completed" -> complete(event.get("usage"));
            case "turn.failed" -> {
                malformed |= !event.path("error").path("message").isTextual();
                finish(Status.TURN_FAILED);
            }
            case "error" -> malformed |= !event.path("message").isTextual();
            default -> {
            }
        }
    }

    private void acceptThread(JsonNode value) {
        Optional<UUID> reported = value.isTextual() ? CodexSessionStore.parseThreadId(value.textValue()) : Optional.empty();
        if (reported.isEmpty() || threadId.isPresent() || terminal != null
                || (expectedThreadId.isPresent() && !expectedThreadId.equals(reported))) {
            malformed = true;
            return;
        }
        threadId = reported;
    }

    private void complete(JsonNode value) {
        if (value != null && !value.isNull()) {
            if (!value.isObject()) {
                malformed = true;
            } else {
                usage = Optional.of(new Usage(readCount(value, "input_tokens"), readCount(value, "cached_input_tokens"),
                        readCount(value, "cache_write_input_tokens"), readCount(value, "output_tokens"),
                        readCount(value, "reasoning_output_tokens")));
            }
        }
        finish(Status.SUCCESS);
    }

    private OptionalLong readCount(JsonNode usage, String field) {
        JsonNode value = usage.get(field);
        if (value == null || value.isNull()) {
            return OptionalLong.empty();
        }
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < 0) {
            malformed = true;
            return OptionalLong.empty();
        }
        return OptionalLong.of(value.longValue());
    }

    private void finish(Status status) {
        if (terminal != null) {
            malformed = true;
        }
        terminal = status;
    }
}
