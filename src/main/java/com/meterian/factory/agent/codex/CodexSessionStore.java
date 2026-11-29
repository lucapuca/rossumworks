package com.meterian.factory.agent.codex;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.meterian.factory.agent.codex.CodexRunReport.Status;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Optional;
import java.util.UUID;

final class CodexSessionStore {

    private static final int MAXIMUM_MAPPING_BYTES = 64 * 1024;
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    private final Path directory;

    CodexSessionStore(Path directory) throws IOException {
        var privatePermissions = PosixFilePermissions.fromString("rwx------");
        Files.createDirectories(directory, PosixFilePermissions.asFileAttribute(privatePermissions));
        this.directory = directory.toRealPath();
        if (!Files.getPosixFilePermissions(this.directory).equals(privatePermissions)) {
            throw new IOException("The Codex mapping directory must have mode 0700.");
        }
    }

    Path directory() {
        return directory;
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

    /** Publishes the complete mapping in one operation and fails if the name already exists. */
    boolean remember(UUID logicalId, Mapping mapping) throws IOException {
        var document = JSON.createObjectNode()
                .put("version", 1)
                .put("workspace", mapping.workspace().path().toString())
                .put("workspaceFileKey", mapping.workspace().fileKey())
                .put("codexHome", mapping.codexHome().toString())
                .put("threadId", mapping.threadId().toString());
        Path temporary = Files.createTempFile(directory, ".session-", ".tmp",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        try {
            Files.write(temporary, JSON.writeValueAsBytes(document));
            Files.createLink(mappingPath(logicalId), temporary);
            return true;
        } catch (FileAlreadyExistsException exception) {
            return false;
        } finally {
            Files.deleteIfExists(temporary);
        }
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
                    || document.path("version").intValue() != 1) {
                throw new InvalidMappingException();
            }
            Workspace workspace = new Workspace(readAbsolutePath(document, "workspace"),
                    readText(document, "workspaceFileKey"));
            Path codexHome = readAbsolutePath(document, "codexHome");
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
        return directory.resolve(logicalId + ".json");
    }

    record Mapping(Workspace workspace, Path codexHome, UUID threadId) {
        Optional<Status> verify(Workspace requestedWorkspace, Path requestedHome) {
            if (!workspace.path().equals(requestedWorkspace.path())) {
                return Optional.of(Status.WORKSPACE_MISMATCH);
            }
            if (!workspace.equals(requestedWorkspace) || !codexHome.equals(requestedHome)) {
                return Optional.of(Status.STALE_MAPPING);
            }
            return Optional.empty();
        }
    }

    record Workspace(Path path, String fileKey) {
        static Workspace of(Path directory) throws IOException {
            Path path = directory.toRealPath();
            BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class);
            if (!attributes.isDirectory() || attributes.fileKey() == null) {
                throw new IOException("The Codex workspace has no directory identity.");
            }
            return new Workspace(path, attributes.fileKey().toString());
        }
    }

    static final class InvalidMappingException extends Exception {
    }
}
