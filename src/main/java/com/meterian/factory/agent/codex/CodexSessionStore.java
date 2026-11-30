package com.meterian.factory.agent.codex;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.meterian.factory.agent.codex.CodexRunReport.Status;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;

final class CodexSessionStore {

    private static final int MAXIMUM_MAPPING_BYTES = 64 * 1024;
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    private final CodexDirectory directory;
    private final Path configuredDirectory;
    private final PersistenceHook hook;

    CodexSessionStore(Path directory) throws IOException {
        this(directory, stage -> { });
    }

    CodexSessionStore(Path directory, PersistenceHook hook) throws IOException {
        configuredDirectory = directory.toAbsolutePath();
        if (Files.notExists(configuredDirectory)) {
            CodexDirectory.readSafeParent(configuredDirectory.getParent());
            try {
                Files.createDirectory(configuredDirectory,
                        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            } catch (FileAlreadyExistsException exception) {
                // Another worker created the store. Verify it below.
            }
        }
        this.directory = CodexDirectory.readPrivate(configuredDirectory);
        this.hook = hook;
    }

    CodexDirectory directory() {
        return directory;
    }

    void revalidate() throws IOException {
        if (!directory.sameDirectory(CodexDirectory.readPrivate(configuredDirectory))) {
            throw new IOException("The Codex mapping directory changed.");
        }
    }

    Optional<Mapping> find(UUID logicalId) throws IOException, InvalidMappingException {
        Path file = mappingPath(logicalId);
        try {
            BasicFileAttributes attributes = Files.readAttributes(file, BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS);
            if (!attributes.isRegularFile()) {
                throw new InvalidMappingException();
            }
            try (InputStream input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                return Optional.of(decode(input.readNBytes(MAXIMUM_MAPPING_BYTES + 1)));
            }
        } catch (NoSuchFileException exception) {
            return Optional.empty();
        }
    }

    Publication remember(UUID logicalId, Mapping mapping, BooleanSupplier commitPublication) throws IOException {
        var document = JSON.createObjectNode()
                .put("version", 2)
                .put("workspace", mapping.workspace().path().toString())
                .put("workspaceFileKey", mapping.workspace().fileKey())
                .put("codexHome", mapping.codexHome().path().toString())
                .put("codexHomeFileKey", mapping.codexHome().fileKey())
                .put("threadId", mapping.threadId().toString());
        Path temporary = Files.createTempFile(directory.path(), ".session-", ".tmp",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Publication publication;
        try {
            ByteBuffer content = ByteBuffer.wrap(JSON.writeValueAsBytes(document));
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                while (content.hasRemaining()) {
                    channel.write(content);
                }
                hook.at(Stage.FORCE_CONTENTS);
                channel.force(true);
            }
            hook.at(Stage.BEFORE_LINK);
            publication = commitPublication.getAsBoolean() ? publish(logicalId, temporary) : Publication.SKIPPED;
        } finally {
            try {
                hook.at(Stage.CLEANUP);
                Files.deleteIfExists(temporary);
            } catch (IOException ignored) {
                // A private temporary file cannot serve as a mapping.
            }
        }
        return publication;
    }

    private Publication publish(UUID logicalId, Path temporary) {
        try {
            hook.at(Stage.LINK);
            Files.createLink(mappingPath(logicalId), temporary);
        } catch (FileAlreadyExistsException exception) {
            return Publication.EXISTS;
        } catch (IOException exception) {
            return Publication.UNCERTAIN;
        }
        try {
            hook.at(Stage.SYNC_DIRECTORY);
            syncDirectory(directory.path());
            return Publication.DURABLE;
        } catch (IOException exception) {
            return Publication.UNCERTAIN;
        }
    }

    static void syncDirectory(Path directory) throws IOException {
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }

    enum Publication { SKIPPED, EXISTS, DURABLE, UNCERTAIN, PREPARATION_FAILED }

    enum Stage {
        FORCE_CONTENTS, BEFORE_LINK, LINK, SYNC_DIRECTORY, CLEANUP,
        PREPARE_RECOVERY_INDEX, SYNC_RECOVERY_INDEXES, SYNC_RECOVERY_RECORD, CLEAR_RECOVERY_RECORD
    }

    @FunctionalInterface
    interface PersistenceHook {
        void at(Stage stage) throws IOException;
    }

    static Optional<UUID> parseThreadId(String value) {
        if (value.length() != 36) {
            return Optional.empty();
        }
        try {
            UUID threadId = UUID.fromString(value);
            return threadId.toString().equalsIgnoreCase(value) ? Optional.of(threadId) : Optional.empty();
        } catch (IllegalArgumentException exception) {
            return Optional.empty();
        }
    }

    private Mapping decode(byte[] bytes) throws InvalidMappingException {
        if (bytes.length > MAXIMUM_MAPPING_BYTES) {
            throw new InvalidMappingException();
        }
        try {
            JsonNode document = JSON.readTree(bytes);
            if (document == null || !document.isObject() || !document.path("version").isInt()
                    || document.path("version").intValue() != 2) {
                throw new InvalidMappingException();
            }
            CodexDirectory workspace = new CodexDirectory(readAbsolutePath(document, "workspace"),
                    readText(document, "workspaceFileKey"));
            CodexDirectory codexHome = new CodexDirectory(readAbsolutePath(document, "codexHome"),
                    readText(document, "codexHomeFileKey"));
            UUID threadId = parseThreadId(readText(document, "threadId")).orElseThrow(InvalidMappingException::new);
            return new Mapping(workspace, codexHome, threadId);
        } catch (IOException | InvalidPathException exception) {
            throw new InvalidMappingException();
        }
    }

    private static Path readAbsolutePath(JsonNode document, String field) throws InvalidMappingException {
        Path path = Path.of(readText(document, field));
        if (!path.isAbsolute() || !path.normalize().equals(path)) {
            throw new InvalidMappingException();
        }
        return path;
    }

    private static String readText(JsonNode document, String field) throws InvalidMappingException {
        JsonNode value = document.path(field);
        if (!value.isTextual() || value.textValue().isBlank()) {
            throw new InvalidMappingException();
        }
        return value.textValue();
    }

    private Path mappingPath(UUID logicalId) {
        return directory.path().resolve(logicalId + ".json");
    }

    record Mapping(CodexDirectory workspace, CodexDirectory codexHome, UUID threadId) {
        Optional<Status> verify(CodexDirectory requestedWorkspace, CodexDirectory requestedHome) {
            if (!workspace.sameDirectory(requestedWorkspace)) {
                return Optional.of(workspace.path().equals(requestedWorkspace.path())
                        ? Status.STALE_MAPPING : Status.WORKSPACE_MISMATCH);
            }
            if (!codexHome.sameDirectory(requestedHome)) {
                return Optional.of(Status.STALE_MAPPING);
            }
            return Optional.empty();
        }
    }

    static final class InvalidMappingException extends Exception {
    }
}
