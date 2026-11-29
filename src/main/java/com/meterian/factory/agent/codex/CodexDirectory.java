package com.meterian.factory.agent.codex;

import com.meterian.factory.file.PrivateFolderRule;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

record CodexDirectory(Path path, String fileKey) {

    static CodexDirectory read(Path directory) throws IOException {
        Path path = directory.toRealPath();
        BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isDirectory() || attributes.fileKey() == null) {
            throw new IOException("The Codex directory has no verifiable identity.");
        }
        return new CodexDirectory(path, attributes.fileKey().toString());
    }

    static CodexDirectory readPrivate(Path directory) throws IOException {
        CodexDirectory identity = read(directory);
        int userId = PrivateFolderRule.ProcessIdentity.current().userId();
        verifyAncestors(identity.path(), userId);
        if ((Integer) Files.getAttribute(identity.path(), "unix:uid", LinkOption.NOFOLLOW_LINKS) != userId
                || !Files.getPosixFilePermissions(identity.path()).equals(PosixFilePermissions.fromString("rwx------"))) {
            throw new IOException("A Codex state directory must belong to the worker and have mode 0700.");
        }
        return identity;
    }

    static void readSafeParent(Path directory) throws IOException {
        verifyAncestors(read(directory).path(), PrivateFolderRule.ProcessIdentity.current().userId());
    }

    private static void verifyAncestors(Path directory, int userId) throws IOException {
        for (Path ancestor = directory; ancestor != null; ancestor = ancestor.getParent()) {
            int owner = (Integer) Files.getAttribute(ancestor, "unix:uid", LinkOption.NOFOLLOW_LINKS);
            if ((ancestor.getParent() != null && owner != userId && owner != 0) || (PrivateFolderRule.readMode(ancestor) & 0022) != 0) {
                throw new IOException("A Codex state directory has an unsafe ancestor.");
            }
        }
    }

    boolean sameDirectory(CodexDirectory other) {
        return fileKey.equals(other.fileKey);
    }

    boolean overlaps(CodexDirectory other) throws IOException {
        return isAncestorOf(other.path) || other.isAncestorOf(path);
    }

    private boolean isAncestorOf(Path directory) throws IOException {
        for (Path ancestor = directory; ancestor != null; ancestor = ancestor.getParent()) {
            if (sameDirectory(read(ancestor))) {
                return true;
            }
        }
        return false;
    }

    void rejectTemporaryPlacement(Map<String, String> environment) throws IOException {
        List<Path> roots = new ArrayList<>(List.of(Path.of("/tmp"), Path.of("/var/tmp"), Path.of("/var/folders"),
                Path.of("/run/user"), Path.of("/dev/shm")));
        for (String variable : List.of("TMPDIR", "TMP", "TEMP")) {
            String value = environment.get(variable);
            if (value != null && !value.isBlank() && Path.of(value).isAbsolute()) {
                roots.add(Path.of(value));
            }
        }
        for (Path root : roots) {
            if (Files.isDirectory(root) && read(root).isAncestorOf(path)) {
                throw new IOException("The Codex state must be outside temporary directories.");
            }
        }
    }
}
