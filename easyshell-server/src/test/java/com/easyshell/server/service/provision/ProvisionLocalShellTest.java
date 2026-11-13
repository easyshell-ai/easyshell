package com.easyshell.server.service.provision;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.*;

/** Execute shell semantics in a disposable directory: never systemd or target paths. */
class ProvisionLocalShellTest {
    @TempDir Path root;
    private int shell(String script)throws Exception{
        Process p=new ProcessBuilder("/bin/sh","-c",script).directory(root.toFile()).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        if(!p.waitFor(5,TimeUnit.SECONDS)){p.destroyForcibly();throw new AssertionError("Shell fixture timed out");}return p.exitValue();
    }
    @Test void privateFirstByteNoClobberAndAllSecretAliasesRemoved()throws Exception{
        assertThat(shell("umask 077; mkdir -m 700 config && (set -C; : > config/.agent-new) && test \"$(stat -c %a config/.agent-new)\" = 600 && printf synthetic-secret > config/.agent-new && ln -T config/.agent-new config/agent.yaml && unlink config/.agent-new")).isZero();
        assertThat(Files.readString(root.resolve("config/agent.yaml"))).isEqualTo("synthetic-secret");
        assertThat(Files.exists(root.resolve("config/.agent-new"))).isFalse();
        assertThat(shell("printf old > existing; printf new > staged; ln -T staged existing")).isNotZero();
        assertThat(Files.readString(root.resolve("existing"))).isEqualTo("old");
        assertThat(shell("ln -s missing dangling; ln -T staged dangling")).isNotZero();
        assertThat(Files.isSymbolicLink(root.resolve("dangling"))).isTrue();
        assertThat(shell("test ! -L config/agent.yaml && unlink config/agent.yaml && rmdir config")).isZero();
    }
    @Test void processProofExecutesAgainstKernelZombieExitedAndAmbiguousFixtures()throws Exception{
        Path proc=root.resolve("proc");Files.createDirectories(proc.resolve("1"));
        String proof=JschHostProvisionTransport.noOwnedProcess().replace("/proc",proc.toString());
        // A kernel thread has no exe symlink; PF_KTHREAD is bit 0x00200000.
        Files.writeString(proc.resolve("1/stat"),"1 (kernel worker) S 0 0 0 0 0 2097152 0\n");
        assertThat(shell(proof)).isZero();
        Files.writeString(proc.resolve("1/stat"),"1 (zombie) Z 0 0 0 0 0 0 0\n");assertThat(shell(proof)).isZero();
        Files.writeString(proc.resolve("1/stat"),"1 (userspace) S 0 0 0 0 0 0 0\n");assertThat(shell(proof)).isNotZero();
        Files.createSymbolicLink(proc.resolve("1/exe"),Path.of("/opt/easyshell/easyshell-agent"));assertThat(shell(proof)).isNotZero();
        Files.delete(proc.resolve("1/exe"));Files.createSymbolicLink(proc.resolve("1/exe"),Path.of("/usr/bin/other"));assertThat(shell(proof)).isZero();
        Files.createDirectories(proc.resolve("2"));Files.writeString(proc.resolve("2/stat"),"invalid");assertThat(shell(proof)).isNotZero();
    }
}
