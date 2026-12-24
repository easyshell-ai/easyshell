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

    @Test void detectsLocalAndLoadedOverridesWithoutReadingOrChangingThem() throws Exception {
        String probe = "result=$(" + JschHostProvisionTransport.SERVICE_LAYOUT.replace("/etc/", "./etc/") + ") && ";
        String clear = "systemctl() { printf 'DropInPaths=\\n'; }; ";
        assertThat(shell(clear + probe + "test \"$result\" = clear")).isZero();
        assertThat(shell("systemctl() { printf 'DropInPaths=/run/systemd/system/override.conf\\n'; }; "
                + probe + "test \"$result\" = dropin")).isZero();
        assertThat(shell("systemctl() { return 1; }; " + probe + "true")).isNotZero();
        Path dir = Files.createDirectories(root.resolve("etc/systemd/system/easyshell-agent.service.d"));
        Path override = Files.writeString(dir.resolve("20-controller-link.conf"), "[Unit]\nAfter=link.service\n");
        assertThat(shell(clear + probe + "test \"$result\" = dropin")).isZero();
        assertThat(Files.readString(override)).isEqualTo("[Unit]\nAfter=link.service\n");
        Files.createSymbolicLink(Files.createDirectories(root.resolve("etc/init.d")).resolve("easyshell-agent"),
                Path.of("missing"));
        assertThat(shell(clear + probe + "test \"$result\" = init")).isZero();
    }

    @Test void archivesOnlyPrivateAgentOverridesAndNeverReplacesAnExistingBackup() throws Exception {
        String unit = "./etc/systemd/system/easyshell-agent.service";
        Path service = root.resolve(unit);
        Path dir = Files.createDirectories(root.resolve(unit + ".d"));
        Files.writeString(service, JschHostProvisionTransport.unit());
        Path file = dir.resolve("20-controller-link.conf");
        String config = "[Unit]\nWants=link.service\nAfter=link.service\n[Service]\nEnvironment=SSL_CERT_FILE=/etc/ca.pem\n";
        Files.writeString(file, config);
        String attempt = java.util.UUID.randomUUID().toString();
        Path backup = root.resolve(unit + ".d.pre-takeover-" + attempt);
        String script = """
                systemctl() {
                    case "$*" in
                        *DropInPaths*) echo "DropInPaths=./etc/systemd/system/easyshell-agent.service.d/20-controller-link.conf" ;;
                        *FragmentPath*) echo "FragmentPath=./etc/systemd/system/easyshell-agent.service" ;;
                        *MainPID*) echo "MainPID=0" ;;
                        *NeedDaemonReload*) echo "NeedDaemonReload=no" ;;
                        *) exit 1 ;;
                    esac
                }
                """ + JschHostProvisionTransport.archiveOverrides(attempt)
                .replace("/etc/", "./etc/").replaceAll("0:(?=[67])", Files.getAttribute(root, "unix:uid") + ":");
        assertThat(shell("chmod 755 etc/systemd/system/*.d && chmod 644 etc/systemd/system/*.service etc/systemd/system/*.d/*.conf")).isZero();
        Files.createDirectory(backup);
        assertThat(shell(script)).isNotZero();
        Files.delete(backup);
        Files.createSymbolicLink(dir.resolve("extra.conf"), file);
        assertThat(shell(script)).isNotZero();
        Files.delete(dir.resolve("extra.conf"));
        Files.writeString(file, "[Service]\nExecStop=/usr/bin/false\n");
        assertThat(shell(script)).isNotZero();
        Files.writeString(file, config);
        assertThat(shell(script.replace("DropInPaths=./etc/", "DropInPaths=/run/"))).isNotZero();
        assertThat(shell(script.replace("echo \"NeedDaemonReload=no\"", "echo \"NeedDaemonReload=yes\""))).isNotZero();
        assertThat(shell(script)).isZero();
        assertThat(Files.exists(dir)).isFalse();
        assertThat(Files.readString(backup.resolve(file.getFileName()))).isEqualTo(config);
        assertThat(Files.readString(service)).isEqualTo(JschHostProvisionTransport.unit());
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

    @Test void changedConfigIsMovedToPrivateBackupAndNeverOverwritesAnExistingBackup() throws Exception {
        // Use the fixture owner's UID so this also runs in non-root CI.
        String uid = Files.getAttribute(root, "unix:uid").toString();
        String archive = "true" + JschHostProvisionTransport.archivePrivateConfig("agent.yaml", "saved")
                .replace(" = 0:600:1", " = " + uid + ":600:1");
        assertThat(shell("umask 077; printf changed > agent.yaml; " + archive)).isZero();
        assertThat(Files.readString(root.resolve("saved/agent.yaml"))).isEqualTo("changed");
        assertThat(Files.exists(root.resolve("agent.yaml"))).isFalse();
        assertThat(shell("test \"$(stat -c %a saved)\" = 700 && test \"$(stat -c %a saved/agent.yaml)\" = 600")).isZero();

        assertThat(shell("umask 077; printf newer > agent.yaml; " + archive)).isNotZero();
        assertThat(Files.readString(root.resolve("agent.yaml"))).isEqualTo("newer");
        assertThat(Files.readString(root.resolve("saved/agent.yaml"))).isEqualTo("changed");
        assertThat(shell("ln -s agent.yaml other.yaml && true" + JschHostProvisionTransport.archivePrivateConfig("other.yaml", "other-backup")
                .replace(" = 0:600:1", " = " + uid + ":600:1"))).isNotZero();
        assertThat(Files.exists(root.resolve("other-backup"))).isFalse();
    }

    @Test void uninstallArchivesLegacyAndCurrentReinstallBackupsWithoutFollowingLinks() throws Exception {
        String uid = Files.getAttribute(root, "unix:uid").toString();
        String current = "fe000000-0000-0000-0000-000000000001";
        String legacy = "fe000000-0000-0000-0000-000000000002";
        String symlink = "fe000000-0000-0000-0000-000000000003";
        assertThat(shell("umask 077; mkdir -m 700 install archive; printf current > install/easyshell-agent; "
                + "chmod 700 install/easyshell-agent; true"
                + JschHostProvisionTransport.stageReinstallBackup("install", current).replace(" = 0:", " = " + uid + ":"))).isZero();
        assertThat(shell("umask 077; printf old > install/.backup-" + legacy + "; chmod 700 install/.backup-" + legacy
                + "; ln -s easyshell-agent install/.backup-" + symlink + "; true"
                + JschHostProvisionTransport.archiveReinstallBackups("install", "archive").replace("0:700", uid + ":700"))).isZero();
        assertThat(Files.readString(root.resolve("archive/backups/reinstall-" + current + "/easyshell-agent"))).isEqualTo("current");
        assertThat(Files.readString(root.resolve("archive/legacy-reinstall/.backup-" + legacy))).isEqualTo("old");
        assertThat(Files.isSymbolicLink(root.resolve("install/.backup-" + symlink))).isTrue();
        assertThat(Files.exists(root.resolve("install/backups"))).isFalse();
        assertThat(Files.exists(root.resolve("install/.backup-" + legacy))).isFalse();
    }

    @Test void takeoverRecognizesOnlyAnEntireRootOfProvenLegacyReinstallBackups() throws Exception {
        String uid = Files.getAttribute(root, "unix:uid").toString();
        String proof = JschHostProvisionTransport.legacyBackupOnlyRootProof("install").replace("0:700", uid + ":700");
        String backup = "install/.backup-fe000000-0000-0000-0000-000000000001";
        assertThat(shell("umask 077; mkdir -m 700 install; " + proof)).isNotZero();
        assertThat(shell("printf old > " + backup + "; chmod 700 " + backup + "; " + proof)).isZero();
        assertThat(shell("mkdir -m 700 install/.operation-lock; " + proof)).isNotZero();
        assertThat(shell("rmdir install/.operation-lock; ln -s " + backup + " install/.unexpected; " + proof)).isNotZero();
        assertThat(Files.readString(root.resolve(backup))).isEqualTo("old");
    }
}
