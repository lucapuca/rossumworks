package com.meterian.factory.agent.codex;

import com.meterian.factory.file.PrivateFolderRule;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

record CodexDirectory(Path path, String fileKey) {

    private static final Set<String> LINUX_FILE_SYSTEMS = Set.of("ext2", "ext3", "ext4", "xfs", "btrfs", "overlay");
    private static final String MAC_ACL_HELPER = "ROSSUMWORKS_CODEX_MAC_ACL_HELPER";
    private static final int ACL_OUTPUT_LIMIT = 64 * 1024;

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
        verifyAncestors(identity.path(), userId, true);
        if ((Integer) Files.getAttribute(identity.path(), "unix:uid", LinkOption.NOFOLLOW_LINKS) != userId
                || (PrivateFolderRule.readMode(identity.path()) & 07777) != 0700) {
            throw new IOException("A Codex state directory must belong to the worker and have mode 0700.");
        }
        return identity;
    }

    static void readSafeParent(Path directory) throws IOException {
        verifyAncestors(read(directory).path(), PrivateFolderRule.ProcessIdentity.current().userId(), false);
    }

    private static void verifyAncestors(Path directory, int userId, boolean privateLeaf) throws IOException {
        boolean mac = System.getProperty("os.name").equals("Mac OS X");
        Set<String> supported = mac ? Set.of("apfs") : LINUX_FILE_SYSTEMS;
        List<MacDirectory> macDirectories = new ArrayList<>();
        try {
            for (Path ancestor = directory; ancestor != null; ancestor = ancestor.getParent()) {
                var attributes = Files.readAttributes(ancestor, mac ? "unix:uid,mode,dev,ino" : "unix:uid,mode",
                        LinkOption.NOFOLLOW_LINKS);
                int owner = (Integer) attributes.get("uid");
                int mode = (Integer) attributes.get("mode");
                if ((ancestor.getParent() != null && owner != userId && owner != 0)
                        || (mode & 0022) != 0) {
                    throw new IOException("A Codex state directory has an unsafe ancestor.");
                }
                if (!supported.contains(Files.getFileStore(ancestor).type())) {
                    throw new IOException("A Codex state directory has an unsupported file system.");
                }
                if (mac) {
                    String identity = attributes.get("dev") + " " + Long.toUnsignedString((Long) attributes.get("ino"));
                    macDirectories.add(new MacDirectory(ancestor, identity));
                }
            }
        } catch (UnsupportedOperationException | IllegalArgumentException exception) {
            throw new IOException("Cannot verify Codex directory permissions.", exception);
        }
        if (mac) {
            verifyMacAccessControls(macDirectories, privateLeaf);
        }
    }

    private static Path macAclHelper() throws IOException {
        String configured = System.getenv(MAC_ACL_HELPER);
        if (configured != null && !configured.isBlank()) {
            try {
                Path path = Path.of(configured);
                if (path.isAbsolute()) {
                    return path;
                }
            } catch (InvalidPathException exception) {
                throw new IOException("Invalid macOS ACL helper path.", exception);
            }
        }
        throw new IOException("Set " + MAC_ACL_HELPER + " to the absolute path of the trusted macOS ACL helper.");
    }

    private static void verifyMacAccessControls(List<MacDirectory> directories, boolean privateLeaf) throws IOException {
        List<String> command = new ArrayList<>(List.of(macAclHelper().toString()));
        directories.forEach(directory -> command.add(directory.path().toString()));
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment().clear();
        builder.environment().put("LC_ALL", "C");
        Process inspection = builder.start();
        var output = CodexProcess.task(() -> {
            try (var stream = inspection.getInputStream()) {
                return stream.readNBytes(ACL_OUTPUT_LIMIT + 1);
            }
        });
        try {
            byte[] bytes = output.get(5, TimeUnit.SECONDS);
            if (!inspection.waitFor(1, TimeUnit.SECONDS) || inspection.exitValue() != 0 || bytes.length > ACL_OUTPUT_LIMIT
                    || !isAcceptedMacAclOutput(new String(bytes, StandardCharsets.US_ASCII),
                            directories.stream().map(MacDirectory::identity).toList(), privateLeaf)) {
                throw new IOException("A Codex state directory has an unsupported ACL or its ACL status is unavailable.");
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while verifying Codex directory ACLs.", exception);
        } catch (ExecutionException | TimeoutException exception) {
            throw new IOException("Cannot verify Codex directory ACLs.", exception);
        } finally {
            inspection.destroyForcibly();
        }
    }

    static boolean isAcceptedMacAclOutput(String output, List<String> identities, boolean privateLeaf) {
        String[] lines = output.split("\n", -1);
        if (lines.length != identities.size() + 1 || !lines[lines.length - 1].isEmpty()) {
            return false;
        }
        for (int i = 0; i < identities.size(); i++) {
            String identity = identities.get(i);
            boolean allowProtectiveAcl = i != 0 || !privateLeaf;
            if (!lines[i].equals(identity + " ACL_FREE")
                    && !(allowProtectiveAcl && lines[i].equals(identity + " PROTECTIVE"))) {
                return false;
            }
        }
        return true;
    }

    private record MacDirectory(Path path, String identity) { }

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
