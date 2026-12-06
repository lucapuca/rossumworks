package com.meterian.factory.agent.codex;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.meterian.factory.agent.codex.CodexRunReport.Status;
import com.meterian.factory.agent.codex.CodexSessionStore.PersistenceHook;
import com.meterian.factory.agent.codex.CodexSessionStore.Stage;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

final class CodexOwnership implements AutoCloseable {

    // Closing a second channel to a locked inode can release this JVM's operating system lock.
    private static final Set<String> LOCAL_OWNERS = ConcurrentHashMap.newKeySet();

    private final CodexDirectory directory;
    private final PersistenceHook hook;
    private final Path recoveryRecord;
    private FileChannel lockChannel;
    private boolean localOwner;
    private boolean armed;

    CodexOwnership(CodexDirectory directory, PersistenceHook hook) {
        this.directory = directory;
        this.hook = hook;
        recoveryRecord = directory.path().resolve("store.recovery");
    }

    Status acquire() throws IOException {
        localOwner = LOCAL_OWNERS.add(directory.fileKey());
        if (!localOwner) {
            return Status.SESSION_BUSY;
        }
        lockChannel = FileChannel.open(directory.path().resolve("store.lock"),
                Set.of(StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        if (lockChannel.tryLock() == null) {
            return Status.SESSION_BUSY;
        }
        // Include dangling legacy indexes and orphaned records. Only a stopped-store migration can remove them.
        try (var records = Files.newDirectoryStream(directory.path(), "{*.active,*.recovery}")) {
            return records.iterator().hasNext() ? Status.WORKSPACE_QUARANTINED : null;
        } catch (DirectoryIteratorException exception) {
            throw exception.getCause();
        }
    }

    void arm(UUID logicalId, CodexDirectory workspace, CodexDirectory home) throws IOException {
        var record = JsonNodeFactory.instance.objectNode()
                .put("version", 1).put("logicalId", logicalId.toString()).put("ownerPid", ProcessHandle.current().pid())
                .put("workspace", workspace.path().toString()).put("workspaceFileKey", workspace.fileKey())
                .put("codexHome", home.path().toString()).put("codexHomeFileKey", home.fileKey());
        Path store = directory.path();
        CodexSessionStore.syncDirectory(store.getParent());
        Path temporary = Files.createTempFile(store, ".recovery-", ".tmp",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        try {
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                ByteBuffer content = ByteBuffer.wrap(record.toString().getBytes(StandardCharsets.UTF_8));
                while (content.hasRemaining()) {
                    channel.write(content);
                }
                hook.at(Stage.FORCE_RECOVERY_CONTENTS);
                channel.force(true);
            }
            Files.createLink(recoveryRecord, temporary);
            armed = true;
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
        return armed;
    }

    void clear() throws IOException {
        CodexSessionStore.syncDirectory(directory.path());
        hook.at(Stage.CLEAR_RECOVERY_RECORD);
        Files.delete(recoveryRecord);
    }

    @Override
    public void close() throws IOException {
        if (lockChannel != null) {
            lockChannel.close();
        }
        if (localOwner) {
            LOCAL_OWNERS.remove(directory.fileKey());
        }
    }
}
