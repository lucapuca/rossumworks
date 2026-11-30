package com.meterian.factory.agent.codex;

import com.meterian.factory.file.PrivateFolderRule;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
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
import java.util.regex.Pattern;

record CodexDirectory(Path path, String fileKey) {

    private static final Set<String> LINUX_FILE_SYSTEMS = Set.of("ext2", "ext3", "ext4", "xfs", "btrfs", "overlay");
    private static final Pattern MAC_DIRECTORY_LINE = Pattern.compile("d[rwxstST-]{9}[ @] +[0-9]+ +.+");
    private static final int ACL_LISTING_LIMIT = 64 * 1024;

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
                || (PrivateFolderRule.readMode(identity.path()) & 07777) != 0700) {
            throw new IOException("A Codex state directory must belong to the worker and have mode 0700.");
        }
        return identity;
    }

    static void readSafeParent(Path directory) throws IOException {
        verifyAncestors(read(directory).path(), PrivateFolderRule.ProcessIdentity.current().userId());
    }

    private static void verifyAncestors(Path directory, int userId) throws IOException {
        boolean mac = System.getProperty("os.name").equals("Mac OS X");
        Set<String> supported = mac ? Set.of("apfs") : LINUX_FILE_SYSTEMS;
        List<Path> ancestors = new ArrayList<>();
        try {
            for (Path ancestor = directory; ancestor != null; ancestor = ancestor.getParent()) {
                ancestors.add(ancestor);
                int owner = (Integer) Files.getAttribute(ancestor, "unix:uid", LinkOption.NOFOLLOW_LINKS);
                if ((ancestor.getParent() != null && owner != userId && owner != 0)
                        || (PrivateFolderRule.readMode(ancestor) & 0022) != 0) {
                    throw new IOException("A Codex state directory has an unsafe ancestor.");
                }
                if (!supported.contains(Files.getFileStore(ancestor).type())) {
                    throw new IOException("A Codex state directory has an unsupported file system.");
                }
            }
        } catch (UnsupportedOperationException | IllegalArgumentException exception) {
            throw new IOException("Cannot verify Codex directory permissions.", exception);
        }
        if (mac) {
            verifyMacAccessControls(ancestors);
        }
    }

    private static void verifyMacAccessControls(List<Path> ancestors) throws IOException {
        List<String> command = new ArrayList<>(List.of("/bin/ls", "-dlePq"));
        ancestors.forEach(ancestor -> command.add(ancestor.toString()));
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment().clear();
        builder.environment().put("LC_ALL", "C");
        Process listing = builder.start();
        var output = CodexProcess.task(() -> {
            try (var stream = listing.getInputStream()) {
                return stream.readNBytes(ACL_LISTING_LIMIT + 1);
            }
        });
        try {
            byte[] bytes = output.get(5, TimeUnit.SECONDS);
            if (!listing.waitFor(1, TimeUnit.SECONDS) || listing.exitValue() != 0 || bytes.length > ACL_LISTING_LIMIT
                    || !isAclFreeMacListing(new String(bytes, StandardCharsets.US_ASCII), ancestors.size())) {
                throw new IOException("A Codex state directory has an ACL or its ACL status is unavailable.");
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while verifying Codex directory ACLs.", exception);
        } catch (ExecutionException | TimeoutException exception) {
            throw new IOException("Cannot verify Codex directory ACLs.", exception);
        } finally {
            listing.destroyForcibly();
        }
    }

    static boolean isAclFreeMacListing(String output, int directoryCount) {
        List<String> lines = output.lines().toList();
        return lines.size() == directoryCount
                && lines.stream().allMatch(line -> MAC_DIRECTORY_LINE.matcher(line).matches());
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
