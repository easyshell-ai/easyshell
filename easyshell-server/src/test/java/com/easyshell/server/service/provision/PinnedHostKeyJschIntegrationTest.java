package com.easyshell.server.service.provision;

import com.jcraft.jsch.JSch;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Real JSch handshake against an isolated child sshd; no system sshd/known_hosts edits. */
class PinnedHostKeyJschIntegrationTest {

    @BeforeAll
    static void requiresRootSshd() {
        assumeTrue("root".equals(System.getProperty("user.name")), "isolated sshd requires root");
        assumeTrue(Files.isExecutable(Path.of("/usr/sbin/sshd")), "sshd is not installed");
    }

    @Test
    void firstUsePinsThenReconnectSucceedsAndChangedKeyFailsClosed() throws Exception {
        Path dir = Files.createTempDirectory("host-key-pin-",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Process daemon = null;
        try {
            generate(dir.resolve("host"));
            generate(dir.resolve("other"));
            generate(dir.resolve("client"));
            Path authorized = dir.resolve("authorized_keys");
            Files.copy(dir.resolve("client.pub"), authorized);
            Files.setPosixFilePermissions(authorized, PosixFilePermissions.fromString("rw-------"));
            int port;
            try (var socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
                port = socket.getLocalPort();
            }
            Path config = dir.resolve("sshd_config");
            Files.writeString(config, "ListenAddress 127.0.0.1\nPort " + port
                    + "\nHostKey " + dir.resolve("host") + "\nPidFile " + dir.resolve("pid")
                    + "\nAuthorizedKeysFile " + authorized
                    + "\nStrictModes yes\nPermitRootLogin prohibit-password\nPubkeyAuthentication yes"
                    + "\nPasswordAuthentication no\nKbdInteractiveAuthentication no\nUsePAM no"
                    + "\nAllowUsers root\nAllowAgentForwarding no\nAllowTcpForwarding no"
                    + "\nX11Forwarding no\nPermitTunnel no\nGatewayPorts no"
                    + "\nPermitUserEnvironment no\nForceCommand /bin/true\nLogLevel VERBOSE\n");
            Files.writeString(config, "AuthorizedKeysCommand /bin/cat " + authorized
                    + "\nAuthorizedKeysCommandUser root\n", StandardOpenOption.APPEND);
            daemon = new ProcessBuilder("/usr/sbin/sshd", "-D", "-e", "-f", config.toString())
                    .redirectErrorStream(true).redirectOutput(dir.resolve("sshd.log").toFile()).start();
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            boolean listening = false;
            while (System.nanoTime() < until && daemon.isAlive()) {
                try (var socket = new java.net.Socket()) {
                    socket.connect(new java.net.InetSocketAddress("127.0.0.1", port), 100);
                    listening = true;
                    break;
                } catch (java.io.IOException pending) {
                    Thread.sleep(25);
                }
            }
            assertThat(listening).as("fixture sshd started: %s", dir.resolve("sshd.log")).isTrue();

            var first = new PinnedHostKeyRepository(null, null);
            connect(dir, port, first);
            assertThat(first.seenSha256()).matches("[a-f0-9]{64}");

            connect(dir, port, new PinnedHostKeyRepository(first.seenSha256(), null));

            var changed = new PinnedHostKeyRepository("0".repeat(64), null);
            assertThatThrownBy(() -> connect(dir, port, changed)).satisfies(error -> {
                Throwable root = error;
                while (root.getCause() != null) root = root.getCause();
                assertThat(root).isInstanceOf(ProvisionFailure.class);
                assertThat(((ProvisionFailure) root).code()).isEqualTo("SSH_HOST_KEY_CHANGED");
            });
        } finally {
            if (daemon != null) {
                daemon.destroy();
                if (!daemon.waitFor(3, TimeUnit.SECONDS)) {
                    daemon.destroyForcibly();
                    daemon.waitFor(3, TimeUnit.SECONDS);
                }
            }
            try (var files = Files.list(dir)) {
                for (Path file : files.toList()) Files.deleteIfExists(file);
            }
            Files.deleteIfExists(dir);
        }
    }

    private void connect(Path dir, int port, PinnedHostKeyRepository repository) throws Exception {
        var jsch = new JSch();
        jsch.addIdentity(dir.resolve("client").toString());
        var session = jsch.getSession("root", "127.0.0.1", port);
        session.setHostKeyRepository(repository);
        session.setConfig("StrictHostKeyChecking", "yes");
        session.setConfig("PreferredAuthentications", "publickey");
        try {
            session.connect(3000);
            assertThat(session.isConnected()).isTrue();
        } finally {
            session.disconnect();
            jsch.removeAllIdentity();
        }
    }

    private void generate(Path key) throws Exception {
        var process = new ProcessBuilder("/usr/bin/ssh-keygen", "-q", "-t", "ed25519", "-N", "",
                "-f", key.toString()).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        assertThat(process.waitFor(5, TimeUnit.SECONDS)).isTrue();
        assertThat(process.exitValue()).isZero();
    }
}
