package com.meterian.factory.agent.codex;

import com.meterian.factory.agent.codex.CodexRunReport.Status;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

final class CodexOwnership implements AutoCloseable {

    private static final Set<String> LOCAL_LOCKS = ConcurrentHashMap.newKeySet();

    private final CodexDirectory directory;
    private final List<String> localLocks = new ArrayList<>();
    private final List<Path> markers = new ArrayList<>();
    private final List<FileChannel> channels = new ArrayList<>();

    CodexOwnership(CodexDirectory directory) {
        this.directory = directory;
    }

    Status acquire(UUID logicalId, CodexDirectory workspace) throws IOException {
        // The fixed order applies to every worker that opens the same store.
        String workspaceIdentity = key(workspace.fileKey());
        String workspacePath = key(Normalizer.normalize(workspace.path().toString().toLowerCase(Locale.ROOT), Normalizer.Form.NFC));
        for (String name : List.of("session-" + logicalId, "workspace-" + workspaceIdentity, "path-" + workspacePath)) {
            String localKey = directory.fileKey() + "/" + name;
            if (!LOCAL_LOCKS.add(localKey)) {
                return Status.SESSION_BUSY;
            }
            localLocks.add(localKey);
            Path lock = directory.path().resolve(name + ".lock");
            FileChannel channel = FileChannel.open(lock,
                    Set.of(StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS),
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            channels.add(channel);
            try {
                if (channel.tryLock() == null) {
                    return Status.SESSION_BUSY;
                }
            } catch (OverlappingFileLockException exception) {
                return Status.SESSION_BUSY;
            }
            markers.add(directory.path().resolve(name + ".active"));
        }
        for (Path marker : markers) {
            if (!Files.notExists(marker, LinkOption.NOFOLLOW_LINKS)) {
                return Status.WORKSPACE_QUARANTINED;
            }
        }
        return null;
    }

    void arm(UUID logicalId, CodexDirectory workspace) throws IOException {
        byte[] record = (logicalId + "\n" + workspace.fileKey() + "\n" + workspace.path() + "\n")
                .getBytes(StandardCharsets.UTF_8);
        CodexSessionStore.syncDirectory(directory.path().getParent());
        for (Path marker : markers) {
            Files.createFile(marker, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            try (FileChannel channel = FileChannel.open(marker, StandardOpenOption.WRITE)) {
                ByteBuffer content = ByteBuffer.wrap(record);
                while (content.hasRemaining()) {
                    channel.write(content);
                }
                channel.force(true);
            }
        }
        CodexSessionStore.syncDirectory(directory.path());
    }

    void clear() throws IOException {
        for (Path marker : markers) {
            Files.delete(marker);
        }
        CodexSessionStore.syncDirectory(directory.path());
    }

    @Override
    public void close() {
        for (FileChannel channel : channels.reversed()) {
            try {
                channel.close();
            } catch (IOException ignored) {
                // The durable markers still fence an unsafe run.
            }
        }
        localLocks.forEach(LOCAL_LOCKS::remove);
    }

    private static String key(String identity) {
        return UUID.nameUUIDFromBytes(identity.getBytes(StandardCharsets.UTF_8)).toString();
    }
}
