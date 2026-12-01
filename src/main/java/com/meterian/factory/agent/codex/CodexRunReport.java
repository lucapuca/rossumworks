package com.meterian.factory.agent.codex;

import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.UUID;

/** Records the facts of one Codex CLI run. */
public record CodexRunReport(Status status, Optional<UUID> threadId, Optional<Usage> usage, OptionalInt exitCode,
                             boolean quarantined, MappingPublication mappingPublication) {

    public CodexRunReport(Status status, Optional<UUID> threadId, Optional<Usage> usage, OptionalInt exitCode,
                          boolean quarantined) {
        this(status, threadId, usage, exitCode, quarantined, MappingPublication.NONE);
    }

    /** Describes mapping publication by this call. A resume does not publish a new mapping. */
    public enum MappingPublication { NONE, PUBLISHED, UNCERTAIN }

    public enum Status {
        SUCCESS,
        TURN_FAILED,
        PROCESS_EXIT,
        CANCELLED,
        TIMED_OUT,
        INCOMPLETE_OUTPUT,
        MALFORMED_OUTPUT,
        LAUNCH_FAILED,
        IO_FAILED,
        MISSING_MAPPING,
        INVALID_MAPPING,
        WORKSPACE_MISMATCH,
        STALE_MAPPING,
        MAPPING_CONFLICT,
        UNSAFE_CLEANUP,
        UNSAFE_DIRECTORY,
        PERSISTENCE_UNCERTAIN,
        WORKSPACE_QUARANTINED,
        SESSION_BUSY
    }

    /** Counts as reported by Codex. An absent field has an unknown count. */
    public record Usage(OptionalLong inputTokens, OptionalLong cachedInputTokens, OptionalLong cacheWriteInputTokens,
                        OptionalLong outputTokens, OptionalLong reasoningOutputTokens) {
    }

    static CodexRunReport withoutProcess(Status status) {
        return new CodexRunReport(status, Optional.empty(), Optional.empty(), OptionalInt.empty(), status == Status.WORKSPACE_QUARANTINED
                || status == Status.PERSISTENCE_UNCERTAIN);
    }
}
