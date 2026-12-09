package com.easyshell.server.service.inventory;

import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.BuiltinDetectionScriptVerifier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.ServerSocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static com.easyshell.server.service.inventory.HostInventoryProbe.Source.*;
import static com.easyshell.server.service.inventory.HostInventoryProbe.State.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class HostInventoryProbeTest {
    @TempDir Path directory;

    @Test
    void verifiesTheExactShippedScriptAndRejectsIncompleteFrames() {
        var verifier = new BuiltinDetectionScriptVerifier();
        assertThat(verifier.verify(HostInventoryProbe.EVIDENCE_REF, HostInventoryProbe.SCRIPT, 1L))
                .isEqualTo(HostInventoryProbe.EVIDENCE_REF);
        assertThat(verifier.verify(HostInventoryProbe.EVIDENCE_REF, HostInventoryProbe.SCRIPT + "\n", 1L)).isNull();
        assertThat(verifier.verify("builtin:another", HostInventoryProbe.SCRIPT, 1L)).isNull();
        String frame = frame("debian");
        assertThat(HostInventoryProbe.parse(frame)).isEqualTo(HostInventoryProbe.parse(frame.stripTrailing()));
        for (String malformed : new String[]{
                frame.replace("EASYSHELL_HOST_INVENTORY_END|1\n", ""),
                frame.replace("END|OS|COMPLETE|1", "END|OS|COMPLETE|2"),
                frame.replace("END|OS|COMPLETE|1", "END|OS|UNSUPPORTED|1"),
                frame.replace("SECTION|DPKG", "SECTION|OS"),
                frame.replace("ITEM|debian|12|", "ITEM|debian|12|\nITEM|debian|12|"),
                frame.replace("ITEM|debian|12|", "ITEM|debian|12|unexpected"),
                frame + "extra", "x".repeat(HostInventoryProbe.MAX_OUTPUT_BYTES + 1)
        }) {
            assertThatIllegalArgumentException().isThrownBy(() -> HostInventoryProbe.parse(malformed));
        }
    }

    @Test
    @EnabledOnOs(org.junit.jupiter.api.condition.OS.LINUX)
    void discoversUnknownPackagesAndSeparatesRuntimeCoverage() throws Exception {
        try (var socket = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            Path socketPath = directory.resolve("docker.sock");
            socket.bind(UnixDomainSocketAddress.of(socketPath));
            var sections = run(Map.of(
                    "dpkg-query", """
                            printf 'unlisted-application\\t4.7\\tamd64\\thold ok installed\\n'
                            printf 'residual\\t2.0\\tamd64\\tdeinstall ok config-files\\n'
                            """,
                    "rpm", "printf 'rpm-application\\t1:2.0-1\\tx86_64\\n'\n",
                    "pacman", "printf 'arch-application 2.1-1\\n'",
                    "systemctl", "printf '  unknown.timer loaded active waiting ignored description\\n'",
                    "ps", """
                            if [ "$1" = --help ]; then exit 0; fi
                            [ "$*" = '-e -o pid= -o comm=' ] || exit 7
                            printf '  44 unknown-process\\n'
                            """,
                    "docker", """
                            [ "$1" = --host ] && [ "$2" = "unix://$FIXTURE_DOCKER" ] || exit 6
                            [ -z "$DOCKER_CONTEXT$DOCKER_HOST" ] || exit 7
                            printf 'unknown-docker\\tregistry/unknown:3\\trunning\\n'
                            """,
                    "podman", """
                            [ "$1" = --remote=false ] && [ -z "$CONTAINER_HOST" ] || exit 6
                            printf 'unknown-podman\\tregistry/unknown:4\\texited\\n'
                            """
            ), "P:apk-application\nV:1.3-r0\nA:aarch64\n\n", socketPath);
            assertThat(sections).allSatisfy(section -> assertThat(section.state()).isEqualTo(COMPLETE));
            assertThat(sections.get(OS.ordinal()).items()).containsExactly(new HostInventoryProbe.Item("custom-linux", "4.5", null));
            assertThat(sections.get(DPKG.ordinal()).items()).extracting(HostInventoryProbe.Item::name)
                    .containsExactly("unlisted-application");
            assertThat(sections.get(RPM.ordinal()).items()).extracting(HostInventoryProbe.Item::name)
                    .containsExactly("rpm-application");
            assertThat(sections.get(APK.ordinal()).items()).extracting(HostInventoryProbe.Item::name)
                    .containsExactly("apk-application");
            assertThat(sections.get(PACMAN.ordinal()).items()).extracting(HostInventoryProbe.Item::name)
                    .containsExactly("arch-application");
            assertThat(sections.get(SYSTEMD.ordinal()).items())
                    .containsExactly(new HostInventoryProbe.Item("unknown.timer", null, "loaded active waiting"));
            assertThat(sections.get(PROCESS.ordinal()).items())
                    .containsExactly(new HostInventoryProbe.Item("unknown-process", null, "44"));
            assertThat(sections.get(DOCKER.ordinal()).items()).extracting(HostInventoryProbe.Item::name)
                    .containsExactly("unknown-docker");
            assertThat(sections.get(PODMAN.ordinal()).items()).extracting(HostInventoryProbe.Item::name)
                    .containsExactly("unknown-podman");
        }
    }

    @Test
    @EnabledOnOs(org.junit.jupiter.api.condition.OS.LINUX)
    void marksMissingBrokenAndLimitedSourcesIndependently() throws Exception {
        var sections = run(Map.of(
                "dpkg-query", """
                        i=1
                        while [ "$i" -le 1202 ]; do
                            printf 'pkg-%s\\t1\\tamd64\\tinstall ok installed\\n' "$i"
                            i=$((i+1))
                        done
                        """,
                "rpm", "printf 'valid\\t1.0\\tx86_64\\nmalformed\\n'; exit 7\n",
                "systemctl", "exit 1\n",
                "ps", """
                        if [ "$1" = --help ]; then printf 'BusyBox\\n'; exit 1; fi
                        [ "$*" = '-o pid,comm' ] || exit 7
                        printf 'PID COMMAND\\n  44 busybox-name\\n'
                        """
        ), null, directory.resolve("absent.sock"));
        assertThat(sections.get(DPKG.ordinal()).state()).isEqualTo(LIMITED);
        assertThat(sections.get(DPKG.ordinal()).items()).hasSize(1200);
        assertThat(sections.get(RPM.ordinal()).state()).isEqualTo(LIMITED);
        assertThat(sections.get(APK.ordinal()).state()).isEqualTo(UNSUPPORTED);
        assertThat(sections.get(PACMAN.ordinal()).state()).isEqualTo(UNSUPPORTED);
        assertThat(sections.get(SYSTEMD.ordinal()).state()).isEqualTo(FAILED);
        assertThat(sections.get(PROCESS.ordinal()).items()).extracting(HostInventoryProbe.Item::name)
                .containsExactly("busybox-name");
        assertThat(sections.get(DOCKER.ordinal()).state()).isEqualTo(UNSUPPORTED);
        assertThat(sections.get(PODMAN.ordinal()).state()).isEqualTo(UNSUPPORTED);
    }

    private java.util.List<HostInventoryProbe.Section> run(Map<String, String> tools, String apk, Path socket) throws Exception {
        Path bin = Files.createDirectory(directory.resolve("bin"));
        Path os = Files.writeString(directory.resolve("os-release"),
                "ID=\"custom-linux\"\nVERSION_ID='4.5'\nNAME=\"$(exit 8)\"\n");
        Path installed = directory.resolve("apk-installed");
        if (apk != null) Files.writeString(installed, apk);
        for (String name : new String[]{"awk", "cat", "head", "timeout"}) {
            Path executable = Files.exists(Path.of("/usr/bin", name)) ? Path.of("/usr/bin", name) : Path.of("/bin", name);
            Files.createSymbolicLink(bin.resolve(name), executable);
        }
        writeTool(bin, "id", "printf '60000\\n'\n");
        for (var tool : tools.entrySet()) writeTool(bin, tool.getKey(), tool.getValue());
        String script = HostInventoryProbe.SCRIPT.replace("PATH=/usr/sbin:/usr/bin:/sbin:/bin", "PATH='" + bin + "'")
                .replace("/etc/os-release", os.toString())
                .replace("/lib/apk/db/installed", installed.toString())
                .replace("/var/run/docker.sock", socket.toString())
                .replace("/run/user/", directory + "/");
        var command = new ProcessBuilder("/bin/sh", "-c", script).redirectErrorStream(true);
        command.environment().put("DOCKER_HOST", "tcp://example.invalid:2375");
        command.environment().put("DOCKER_CONTEXT", "remote");
        command.environment().put("CONTAINER_HOST", "ssh://example.invalid");
        command.environment().put("FIXTURE_DOCKER", socket.toString());
        var output = directory.resolve("output");
        var process = command.redirectOutput(output.toFile()).start();
        assertThat(process.waitFor(10, TimeUnit.SECONDS)).isTrue();
        assertThat(process.exitValue()).isZero();
        return HostInventoryProbe.parse(new SensitiveDataFilter().filter(Files.readString(output)));
    }

    private static void writeTool(Path bin, String name, String content) throws IOException {
        Path tool = Files.writeString(bin.resolve(name), "#!/bin/sh\n" + content);
        Files.setPosixFilePermissions(tool, PosixFilePermissions.fromString("rwx------"));
    }

    static String frame(String distribution) {
        StringBuilder frame = new StringBuilder("EASYSHELL_HOST_INVENTORY|1\n");
        for (var source : HostInventoryProbe.Source.values()) {
            frame.append("SECTION|").append(source).append('\n');
            if (source == OS) {
                frame.append("ITEM|").append(distribution).append("|12|\nEND|OS|COMPLETE|1\n");
            } else {
                frame.append("END|").append(source).append("|UNSUPPORTED|0\n");
            }
        }
        return frame.append("EASYSHELL_HOST_INVENTORY_END|1\n").toString();
    }
}
