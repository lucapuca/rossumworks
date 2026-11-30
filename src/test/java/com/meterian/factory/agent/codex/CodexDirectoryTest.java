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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class CodexDirectoryTest {

    @TempDir(factory = CodexTestDirectory.class)
    Path temporary;

    @Test
    void rejectsExtendedOrUnverifiableMacAclListings() {
        String first = "drwx------  3 user staff 96 Nov 29 17:23 /one\n";
        String second = "drwx------@ 3 user staff 96 Nov 29 17:23 /two\n";

        assertThat(CodexDirectory.isAclFreeMacListing(first + second, 2)).isTrue();
        assertThat(CodexDirectory.isAclFreeMacListing(first.replace("  3", "+ 3") + second, 2)).isFalse();
        assertThat(CodexDirectory.isAclFreeMacListing(first + second + " 0: group:everyone allow search\n", 2)).isFalse();
        assertThat(CodexDirectory.isAclFreeMacListing(first + "ls: /two: Permission denied\n", 2)).isFalse();
        assertThat(CodexDirectory.isAclFreeMacListing(first, 2)).isFalse();
    }

    @ParameterizedTest
    @EnabledOnOs(OS.MAC)
    @ValueSource(booleans = {false, true})
    void rejectsNativeAclOnThePrivateDirectoryOrAnAncestor(boolean ancestor) throws Exception {
        Path state = Files.createDirectory(temporary.resolve("state"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        CodexDirectory.readPrivate(state);
        Path affected = ancestor ? temporary : state;
        try {
            changeAcl("+a", "everyone allow add_file,search", affected.toString());
            assertThat(Files.getPosixFilePermissions(affected)).isEqualTo(PosixFilePermissions.fromString("rwx------"));
            assertThatThrownBy(() -> CodexDirectory.readPrivate(state)).isInstanceOf(IOException.class)
                    .hasMessageContaining("ACL");
        } finally {
            changeAcl("-N", affected.toString());
        }
        assertThat(CodexDirectory.readPrivate(state).path()).isEqualTo(state.toRealPath());
    }

    @Test
    @EnabledOnOs(OS.MAC)
    void rejectsAnAclThatDeniesPermissionToReadSecurityMetadata() throws Exception {
        Path state = Files.createDirectory(temporary.resolve("state"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        CodexDirectory.readPrivate(state);
        try {
            changeAcl("+a", "everyone allow add_file,search", state.toString());
            changeAcl("+a", "everyone deny readsecurity", state.toString());
            assertThatThrownBy(() -> CodexDirectory.readPrivate(state)).isInstanceOf(IOException.class)
                    .hasMessageContaining("ACL");
        } finally {
            changeAcl("-N", state.toString());
        }
    }

    private static void changeAcl(String... arguments) throws Exception {
        var command = new ArrayList<String>();
        command.add("/bin/chmod");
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
