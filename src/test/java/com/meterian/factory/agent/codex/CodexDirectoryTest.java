package com.meterian.factory.agent.codex;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class CodexDirectoryTest {

    @Test
    void acceptsOnlyExactMacAclResultsForTheExpectedDirectoryIdentities() {
        var identities = List.of("12 100", "12 99");
        String state = "12 100 ACL_FREE\n";
        String parent = "12 99 PROTECTIVE\n";
        String protectiveLeaf = "12 100 PROTECTIVE\n";

        assertThat(CodexDirectory.isAcceptedMacAclOutput(state + parent, identities, true)).isTrue();
        assertThat(CodexDirectory.isAcceptedMacAclOutput(protectiveLeaf + parent, identities, true)).isFalse();
        assertThat(CodexDirectory.isAcceptedMacAclOutput(protectiveLeaf + parent, identities, false)).isTrue();
        assertThat(CodexDirectory.isAcceptedMacAclOutput(parent + state, identities, true)).isFalse();
        assertThat(CodexDirectory.isAcceptedMacAclOutput(state + "13 99 ACL_FREE\n", identities, true)).isFalse();
        assertThat(CodexDirectory.isAcceptedMacAclOutput(state + "12 99 OTHER\n", identities, true)).isFalse();
        assertThat(CodexDirectory.isAcceptedMacAclOutput(state + "probe: Permission denied\n", identities, true)).isFalse();
        assertThat(CodexDirectory.isAcceptedMacAclOutput(state, identities, true)).isFalse();
        assertThat(CodexDirectory.isAcceptedMacAclOutput(state + parent.stripTrailing(), identities, true)).isFalse();
        assertThat(CodexDirectory.isAcceptedMacAclOutput(state + parent + "\n", identities, true)).isFalse();
    }

    @Nested
    @EnabledOnOs(OS.MAC)
    class NativeMacAcl {

        @TempDir(factory = CodexTestDirectory.class)
        Path temporary;

        @ParameterizedTest
        @ValueSource(booleans = {false, true})
        void acceptsAnAclFreeLeafBelowProtectiveHomeAndDocuments(boolean withXattr) throws Exception {
            Path documents = Files.createDirectory(temporary.resolve("Documents"));
            Path state = createPrivateDirectory(documents, "codex home");
            try {
                changeAcl("+a", "group:everyone deny delete", temporary.toString());
                changeAcl("+a", "group:everyone deny delete", documents.toString());
                if (withXattr) {
                    run("/usr/bin/xattr", "-w", "org.rossumworks.acltest", "test", documents.toString());
                    run("/usr/bin/xattr", "-w", "org.rossumworks.acltest", "test", state.toString());
                }
                assertThat(CodexDirectory.readPrivate(state).path()).isEqualTo(state.toRealPath());
                Path mappings = documents.resolve("session mappings");
                assertThat(new CodexSessionStore(mappings).directory().path()).isEqualTo(mappings.toRealPath());
            } finally {
                changeAcl("-N", documents.toString(), temporary.toString());
            }
        }

        @Test
        void rejectsTheProtectiveAclOnAPrivateLeaf() throws Exception {
            Path state = createPrivateDirectory(temporary, "state");
            try {
                changeAcl("+a", "group:everyone deny delete", state.toString());
                assertThatThrownBy(() -> CodexDirectory.readPrivate(state)).isInstanceOf(IOException.class)
                        .hasMessageContaining("ACL");
            } finally {
                changeAcl("-N", state.toString());
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = {false, true})
        void rejectsAGrantOnThePrivateDirectoryOrAnAncestor(boolean ancestor) throws Exception {
            Path state = createPrivateDirectory(temporary, "state");
            CodexDirectory.readPrivate(state);
            Path affected = ancestor ? temporary : state;
            try {
                changeAcl("+a", "group:everyone allow add_file,search", affected.toString());
                assertThat(Files.getPosixFilePermissions(affected)).isEqualTo(PosixFilePermissions.fromString("rwx------"));
                assertThatThrownBy(() -> CodexDirectory.readPrivate(state)).isInstanceOf(IOException.class)
                        .hasMessageContaining("ACL");
            } finally {
                changeAcl("-N", affected.toString());
            }
            assertThat(CodexDirectory.readPrivate(state).path()).isEqualTo(state.toRealPath());
        }

        @ParameterizedTest
        @ValueSource(strings = {"group:everyone deny delete,delete_child", "group:everyone deny delete,directory_inherit",
                "group:everyone deny add_subdirectory"})
        void rejectsUnsupportedAncestorEntries(String entry) throws Exception {
            Path state = createPrivateDirectory(temporary, "state");
            try {
                changeAcl("+a", entry, temporary.toString());
                assertThatThrownBy(() -> CodexDirectory.readPrivate(state)).isInstanceOf(IOException.class)
                        .hasMessageContaining("ACL");
            } finally {
                changeAcl("-N", temporary.toString());
            }
        }

        @Test
        void rejectsAnAdditionalEntryAndAnInheritedEntry() throws Exception {
            Path state = createPrivateDirectory(temporary, "state");
            Path inheritedParent = Files.createDirectory(temporary.resolve("inheritance"));
            try {
                changeAcl("+a", "group:everyone deny delete", temporary.toString());
                changeAcl("+a", "group:everyone allow search", temporary.toString());
                assertThatThrownBy(() -> CodexDirectory.readPrivate(state)).isInstanceOf(IOException.class)
                        .hasMessageContaining("ACL");
            } finally {
                changeAcl("-N", temporary.toString());
            }
            Path child = inheritedParent.resolve("child");
            try {
                changeAcl("+a", "group:everyone deny delete,directory_inherit", inheritedParent.toString());
                Files.createDirectory(child);
                changeAcl("-N", inheritedParent.toString());
                assertThatThrownBy(() -> CodexDirectory.readSafeParent(child)).isInstanceOf(IOException.class)
                        .hasMessageContaining("ACL");
            } finally {
                changeAcl("-N", inheritedParent.toString(), child.toString());
            }
        }

        @Test
        void rejectsAnAclThatDeniesPermissionToReadSecurityMetadata() throws Exception {
            Path state = createPrivateDirectory(temporary, "state");
            CodexDirectory.readPrivate(state);
            try {
                changeAcl("+a", "group:everyone allow add_file,search", state.toString());
                changeAcl("+a#", "0", "group:everyone deny readsecurity", state.toString());
                // macOS may reject the ordinary attribute read before the helper runs.
                assertThatThrownBy(() -> CodexDirectory.readPrivate(state)).isInstanceOf(IOException.class);
            } finally {
                changeAcl("-N", state.toString());
            }
        }
    }

    private static Path createPrivateDirectory(Path parent, String name) throws IOException {
        return Files.createDirectory(parent.resolve(name),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    }

    private static void changeAcl(String... arguments) throws Exception {
        run("/bin/chmod", arguments);
    }

    private static void run(String executable, String... arguments) throws Exception {
        var command = new ArrayList<String>();
        command.add(executable);
        command.addAll(List.of(arguments));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        try {
            assertThat(process.waitFor(5, TimeUnit.SECONDS)).isTrue();
            assertThat(process.exitValue()).as(new String(process.getInputStream().readAllBytes())).isZero();
        } finally {
            process.destroyForcibly();
        }
    }
}
