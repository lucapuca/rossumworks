package com.meterian.factory.agent.codex;

import com.meterian.factory.agent.codex.CodexRunReport.Status;
import com.meterian.factory.agent.codex.CodexSessionStore.PersistenceHook;
import com.meterian.factory.agent.codex.CodexSessionStore.Stage;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

final class CodexOwnership implements AutoCloseable {

    private static final Set<String> LOCAL_LOCKS = ConcurrentHashMap.newKeySet();
    private static final Pattern RECOVERY_NAME = Pattern.compile("run-[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}\\.recovery");

    private final CodexDirectory directory;
    private final PersistenceHook hook;
    private final List<String> localLocks = new ArrayList<>();
    private final List<Path> indexes = new ArrayList<>();
    private final List<FileChannel> channels = new ArrayList<>();
    private Path recoveryRecord;

    CodexOwnership(CodexDirectory directory, PersistenceHook hook) {
        this.directory = directory;
        this.hook = hook;
    }

    static void rejectLegacyRecords(CodexDirectory directory) throws IOException {
        try (var indexes = Files.newDirectoryStream(directory.path(), "*.active")) {
            for (Path index : indexes) {
                try {
                    if (!Files.readAttributes(index, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isSymbolicLink()) {
                        throw new IOException("A legacy Codex recovery record requires offline recovery.");
                    }
                } catch (NoSuchFileException exception) {
                    // A current worker can replace a cleared index.
                }
            }
        }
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
            indexes.add(directory.path().resolve(name + ".active"));
        }
        for (Path index : indexes) {
            if (requiresRecovery(index)) {
                return Status.WORKSPACE_QUARANTINED;
            }
        }
        return null;
    }

    void arm(UUID logicalId, CodexDirectory workspace) throws IOException {
        byte[] record = (logicalId + "\n" + workspace.fileKey() + "\n" + workspace.path() + "\n")
                .getBytes(StandardCharsets.UTF_8);
        Path store = directory.path();
        Path target = Path.of("run-" + UUID.randomUUID() + ".recovery");
        CodexSessionStore.syncDirectory(store.getParent());
        Path temporary = Files.createTempFile(store, ".recovery-", ".tmp",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        try {
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                ByteBuffer content = ByteBuffer.wrap(record);
                while (content.hasRemaining()) {
                    channel.write(content);
                }
                channel.force(true);
            }
            for (Path index : indexes) {
                hook.at(Stage.PREPARE_RECOVERY_INDEX);
                Files.deleteIfExists(index);
                Files.createSymbolicLink(index, target);
            }
            hook.at(Stage.SYNC_RECOVERY_INDEXES);
            CodexSessionStore.syncDirectory(store);
            Files.createLink(store.resolve(target), temporary);
            recoveryRecord = store.resolve(target);
            hook.at(Stage.SYNC_RECOVERY_RECORD);
            CodexSessionStore.syncDirectory(store);
        } finally {
            try {
                Files.deleteIfExists(temporary);
            } catch (IOException ignored) {
                // A temporary file is never a recovery record.
            }
        }
    }

    boolean armed() {
        return recoveryRecord != null;
    }

    void clear() throws IOException {
        hook.at(Stage.CLEAR_RECOVERY_RECORD);
        CodexSessionStore.syncDirectory(directory.path());
        Files.delete(recoveryRecord);
    }

    private boolean requiresRecovery(Path index) {
        if (Files.notExists(index, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        if (!Files.isSymbolicLink(index)) {
            return true;
        }
        try {
            Path target = Files.readSymbolicLink(index);
            return !RECOVERY_NAME.matcher(target.toString()).matches()
                    || !Files.notExists(directory.path().resolve(target), LinkOption.NOFOLLOW_LINKS);
        } catch (IOException exception) {
            return true;
        }
    }

    @Override
    public void close() {
        for (FileChannel channel : channels.reversed()) {
            try {
                channel.close();
            } catch (IOException ignored) {
                // The recovery record still fences an unsafe run.
            }
        }
        localLocks.forEach(LOCAL_LOCKS::remove);
    }

    private static String key(String identity) {
        return UUID.nameUUIDFromBytes(identity.getBytes(StandardCharsets.UTF_8)).toString();
    }
}
