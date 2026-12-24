package com.easyshell.server.service.provision;

import com.easyshell.server.util.CryptoUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import java.time.Instant;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Run the production orchestrator through a stateful fake channel. No sockets or hosts. */
class HostProvisionProtocolTest {
    static class Remote implements ProvisionSshConnection {
        boolean existing,residual,closed,denyKey,privateConfig,unitPublished,configStaging,stopped;
        boolean takeoverMoved,recursiveDelete,backupDeleteAttempt;
        String layout="clear";
        int shapeExit;
        String backupRoot,backupUnit;
        int writes,uploads,links,verifyFailures,verifyAttempts;
        String failAt;
        int unitExit;
        int loadExit;
        String loadState="not-found";
        final Set<String> files=new HashSet<>();
        final List<String> commands = new ArrayList<>();
        final Map<String,byte[]> uploaded=new HashMap<>();
        public void connect(int timeout){if(denyKey)throw new IllegalStateException("HOST_KEY_REJECTED");}
        public String hostKeySha256(){return "a".repeat(64);}
        public Reply command(String cmd,int timeout,AttemptContext context){
            commands.add(cmd);
            if(closed)throw new IllegalStateException("CLOSED");
            if(timeout<=0||timeout>90000)throw new AssertionError("Invalid millisecond budget");
            if(failAt!=null&&cmd.contains(failAt))throw new IllegalStateException("SYNTHETIC_CHANNEL_INTERRUPTION");
            if(cmd.contains("systemctl is-active --quiet easyshell-agent.service") && cmd.contains("sha256sum /proc/$pid/exe")){
                verifyAttempts++;
                if(verifyFailures>0){verifyFailures--;return new Reply(1,"");}
            }
            if(cmd.equals(JschHostProvisionTransport.SERVICE_LAYOUT))return new Reply(0,layout);
            if(cmd.contains("stat -c %u:%a /opt/easyshell/easyshell-agent"))return new Reply(existing?shapeExit:1,"");
            if(cmd.contains("test ! -e /opt/easyshell.pre-takeover-"))return new Reply(0,"");
            if(cmd.contains("systemctl stop easyshell-agent.service") && cmd.contains("for proc in /proc/")){stopped=true;return new Reply(0,"");}
            if(cmd.contains("mv -T -- /opt/easyshell ") && cmd.contains(".pre-takeover-")){
                int at=cmd.indexOf("mv -T -- /opt/easyshell ");
                takeoverMoved=true;backupRoot=cmd.substring(cmd.indexOf("/opt/easyshell.pre-takeover-",at),cmd.indexOf(";",at)).trim();existing=false;return new Reply(0,"");
            }
            if(cmd.equals("uname -m"))return new Reply(0,"x86_64");
            if(cmd.startsWith("systemctl show -p ActiveState easyshell-agent.service"))return new Reply(0,stopped?"inactive":"active");
            if(cmd.startsWith("systemctl list-unit-files"))return new Reply(unitExit,existing?"easyshell-agent.service enabled":"");
            if(cmd.startsWith("systemctl show -p LoadState easyshell-agent.service"))return new Reply(loadExit,loadState);
            if(cmd.contains("printf residual"))return new Reply(0,(existing||residual)?"residual":"clean");
            if(cmd.contains("printf existing"))return new Reply(0,existing?"existing":"absent");
            if(cmd.startsWith("pgrep -x"))return new Reply(existing?0:1,"");
            if(cmd.contains("rm -rf")){recursiveDelete=true;if(cmd.contains(".pre-takeover-"))backupDeleteAttempt=true;}
            if(cmd.contains("mkdir -m 700 -- /opt/easyshell &&")){writes++;if(existing)return new Reply(1,"");existing=true;}
            if(cmd.contains("set -C; : > /opt/easyshell/configs/.agent-new")){privateConfig=true;configStaging=true;writes++;}
            if(cmd.contains("ln -T --")){
                links++;
                if(unitPublished)return new Reply(1,"");
                unitPublished=true;writes++;
            }
            if(cmd.contains("unlink -- /opt/easyshell/configs/.agent-new")){configStaging=false;writes++;}
            return new Reply(0,"");
        }
        public void upload(byte[] bytes,String destination,int timeout,AttemptContext context){
            if(destination.contains(".agent-new")&&!privateConfig)throw new AssertionError("Configuration received bytes before private creation");
            uploads++;files.add(destination);uploaded.put(destination,bytes.clone());
        }
        public void close(){closed=true;}
    }
    private final HostProvisionSettings settings=mock(HostProvisionSettings.class);
    private final HostAgentArtifacts artifacts=mock(HostAgentArtifacts.class);
    private final List<AttemptContext.ManagedChange> lifecycle=new ArrayList<>();
    private AttemptContext context(String operation){
        var snapshot=new HostProvisionSettings.Snapshot("https://example.test","synthetic-secret","unused","unused","","","","test","go1.26.0",new byte[]{1});
        return new AttemptContext(UUID.randomUUID().toString(),UUID.randomUUID().toString(),operation,1,7,"example.test",22,"root","password","encrypted","1",Instant.now().plusSeconds(300),snapshot,stage->{},lifecycle::add);
    }
    private AttemptContext boundContext(String operation){
        var snapshot=new HostProvisionSettings.Snapshot("http://example.test","","unused","unused","","","","test","go1.26.0",new byte[]{1});
        var bound=new AttemptContext.BoundBootstrap("session","ag_bound",3,"e".repeat(43),"http://example.test",true);
        return new AttemptContext(UUID.randomUUID().toString(),UUID.randomUUID().toString(),operation,1,7,"example.test",22,"root","password","encrypted","1",Instant.now().plusSeconds(300),snapshot,stage->{},lifecycle::add,bound);
    }
    private AttemptContext legacyContext(String operation){
        var snapshot=new HostProvisionSettings.Snapshot("https://example.test","","unused","unused","","","","test","go1.26.0",new byte[]{1});
        var legacy=new AttemptContext.LegacyBootstrap("session","ag_legacy","t".repeat(43),"https://example.test");
        return new AttemptContext(UUID.randomUUID().toString(),UUID.randomUUID().toString(),operation,1,7,"example.test",22,"root","password","encrypted","1",Instant.now().plusSeconds(300),snapshot,stage->{},lifecycle::add,null,legacy);
    }
    private JschHostProvisionTransport installer(Remote remote){
        try{when(artifacts.load(any(),anyString())).thenReturn(new HostAgentArtifacts.Binary(new byte[]{1,2},"b".repeat(64),"test"));}catch(Exception impossible){throw new AssertionError(impossible);}
        return new JschHostProvisionTransport(mock(CryptoUtils.class),artifacts,settings,mock(JdbcTemplate.class),new ObjectMapper(),c->remote);
    }
    @Test void systemdPropertyReadsWorkWithoutTheValueFlag() throws Exception {
        assertThat(JschHostProvisionTransport.sdShow("MainPID")).doesNotContain("--value").contains("sed -n");
        var process=new ProcessBuilder("bash","-c","systemctl(){ printf 'MainPID=42\\n'; }; "+JschHostProvisionTransport.sdShow("MainPID")).start();
        assertThat(new String(process.getInputStream().readAllBytes()).trim()).isEqualTo("42");
        assertThat(process.waitFor()).isZero();
    }
    @Test void existingHostInspectionNeverWritesAndInstallCannotAdoptIt() throws Exception {
        var remote=new Remote();remote.existing=true;
        assertThat(installer(remote).execute(context("INSPECT")).status()).isEqualTo("EXISTING_INSTALLATION");
        assertThat(remote.writes).isZero();assertThat(remote.uploads).isZero();assertThat(lifecycle).isEmpty();
        remote=new Remote();remote.existing=true;
        assertThat(installer(remote).execute(context("INSTALL")).status()).isEqualTo("BLOCKED_EXISTING_INSTALLATION");
        assertThat(remote.writes).isZero();assertThat(lifecycle).isEmpty();
    }
    @Test void unprovenResidualPathIsBlockedAndNeverDeleted() throws Exception {
        var inspectRemote=new Remote();inspectRemote.residual=true;
        var inspected=installer(inspectRemote).execute(context("INSPECT"));
        assertThat(inspected.status()).isEqualTo("BLOCKED_EXISTING_INSTALLATION");
        assertThat(inspected.code()).isEqualTo("RESIDUAL_PATH_REQUIRES_MANUAL_CLEANUP");
        assertThat(inspectRemote.recursiveDelete).isFalse();
        assertThat(inspectRemote.writes).isZero();
        var remote=new Remote();remote.residual=true;
        var result=installer(remote).execute(context("INSTALL"));
        assertThat(result.status()).isEqualTo("BLOCKED_EXISTING_INSTALLATION");
        assertThat(result.code()).isEqualTo("RESIDUAL_PATH_REQUIRES_MANUAL_CLEANUP");
        assertThat(remote.recursiveDelete).isFalse();
        assertThat(remote.writes).isZero();assertThat(remote.uploads).isZero();assertThat(lifecycle).isEmpty();
    }

    @Test void takeoverMovesExistingInstallationAsideBeforeFreshInstall()throws Exception{
        var remote=new Remote();remote.existing=true;
        var context=context("TAKEOVER");
        assertThat(installer(remote).execute(context).status()).isEqualTo("INSTALLED_UNVERIFIED");
        assertThat(remote.takeoverMoved).isTrue();
        assertThat(remote.backupRoot).startsWith("/opt/easyshell.pre-takeover-");
        assertThat(remote.backupDeleteAttempt).isFalse();
        assertThat(context.mutated()).isTrue();
        assertThat(lifecycle).hasSize(2);assertThat(lifecycle.get(0).prepared()).isNotNull();
    }

    @Test void confirmedTakeoverArchivesBackupOnlyResidualsBeforeFreshInstallation() throws Exception {
        var remote = new Remote() {
            @Override
            public Reply command(String cmd, int timeout, AttemptContext context) {
                if (cmd.contains("seen=0")) {
                    commands.add(cmd);
                    if (cmd.contains("mv -T -- /opt/easyshell /opt/easyshell.backups-")) residual = false;
                    return new Reply(0, "");
                }
                return super.command(cmd, timeout, context);
            }
        };
        remote.residual = true;
        var attempt = context("TAKEOVER");
        assertThat(installer(remote).execute(attempt).status()).isEqualTo("INSTALLED_UNVERIFIED");
        assertThat(remote.commands).anyMatch(cmd -> cmd.contains("/opt/easyshell.backups-" + attempt.id));
        assertThat(remote.recursiveDelete).isFalse();
    }

    @Test void confirmedTakeoverLeavesAmbiguousResidualsUntouched() throws Exception {
        var remote = new Remote() {
            @Override
            public Reply command(String cmd, int timeout, AttemptContext context) {
                if (cmd.contains("seen=0")) return new Reply(1, "");
                return super.command(cmd, timeout, context);
            }
        };
        remote.residual = true;
        var attempt = context("TAKEOVER");
        assertThat(installer(remote).execute(attempt).code()).isEqualTo("RESIDUAL_PATH_REQUIRES_MANUAL_CLEANUP");
        assertThat(attempt.mutated()).isFalse();
    }

    @Test void missingArtifactsPreventInstallAndTakeoverFromOpeningSsh() throws Exception {
        when(artifacts.load(any(), eq("amd64"))).thenThrow(new ProvisionFailure("AGENT_ARTIFACT_MISSING"));
        var transport = new JschHostProvisionTransport(mock(CryptoUtils.class), artifacts, settings,
                mock(JdbcTemplate.class), new ObjectMapper(), ignored -> {
                    throw new AssertionError("Must not open SSH without an Agent package");
                });
        for (String operation : List.of("INSTALL", "TAKEOVER")) {
            var attempt = context(operation);
            assertThatThrownBy(() -> transport.execute(attempt)).hasMessage("AGENT_ARTIFACT_MISSING");
            assertThat(attempt.mutated()).isFalse();
        }
    }

    @Test void arm64ArtifactFailureLeavesExistingInstallationRunning() throws Exception {
        var remote = new Remote() {
            @Override
            public Reply command(String command, int timeout, AttemptContext context) {
                return "uname -m".equals(command) ? new Reply(0, "aarch64") : super.command(command, timeout, context);
            }
        };
        remote.existing = true;
        var transport = installer(remote);
        when(artifacts.load(any(), eq("arm64"))).thenThrow(new IllegalStateException("ARTIFACT_DIGEST_MISMATCH"));
        var attempt = context("TAKEOVER");
        assertThatThrownBy(() -> transport.execute(attempt)).hasMessage("ARTIFACT_DIGEST_MISMATCH");
        assertThat(remote.stopped).isFalse();
        assertThat(remote.takeoverMoved).isFalse();
        assertThat(attempt.mutated()).isFalse();
    }

    @Test void reportsTheSameBlockerBeforeMutationOnEveryEntryPath() throws Exception {
        var blockers = Map.of("init", "TAKEOVER_INIT_SCRIPT", "dropin", "TAKEOVER_SYSTEMD_DROP_IN",
                "clear", "TAKEOVER_LAYOUT_UNVERIFIED", "local", "TAKEOVER_LAYOUT_UNVERIFIED");
        for (String operation : List.of("INSPECT", "INSTALL", "TAKEOVER")) {
            for (var entry : blockers.entrySet()) {
                var remote = new Remote();
                remote.existing = true;
                remote.layout = entry.getKey();
                remote.shapeExit = 1;
                var attempt = context(operation);
                var result = installer(remote).execute(attempt);
                assertThat(result.status()).isEqualTo("BLOCKED_EXISTING_INSTALLATION");
                assertThat(result.code()).isEqualTo(entry.getValue());
                assertThat(attempt.mutated() || remote.stopped || remote.takeoverMoved).isFalse();
                assertThat(remote.uploads + remote.writes).isZero();
                assertThat(lifecycle).isEmpty();
            }
        }
        var remote = new Remote();
        remote.existing = true;
        remote.layout = "unexpected";
        assertThatThrownBy(() -> installer(remote).execute(context("TAKEOVER")))
                .isInstanceOf(ProvisionFailure.class).hasMessage("UNIT_INSPECTION_FAILED");
        assertThat(remote.stopped).isFalse();
    }

    @Test void localOverridesAreOnlyArchivedByConfirmedTakeoverAndNeverInherited() throws Exception {
        for (String operation : List.of("INSPECT", "INSTALL", "TAKEOVER")) {
            var remote = new Remote();
            remote.existing = true;
            remote.layout = "local";
            var attempt = boundContext(operation);
            var result = installer(remote).execute(attempt);
            if (!"TAKEOVER".equals(operation)) {
                assertThat(result.status()).isEqualTo("INSPECT".equals(operation)
                        ? "EXISTING_INSTALLATION" : "BLOCKED_EXISTING_INSTALLATION");
                assertThat(attempt.mutated() || remote.stopped || remote.takeoverMoved).isFalse();
                assertThat(remote.commands).noneMatch(cmd -> cmd.contains("mv -T"));
                continue;
            }
            assertThat(result.status()).isEqualTo("INSTALLED_UNVERIFIED");
            assertThat(remote.takeoverMoved).isTrue();
            var steps = remote.commands.stream().filter(cmd -> cmd.contains("systemctl stop ")
                    || cmd.contains("mv -Tn ") || cmd.contains("systemctl start ")).toList();
            assertThat(steps).hasSize(3);
            assertThat(steps.get(0)).contains("systemctl stop easyshell-agent.service");
            assertThat(steps.get(1)).contains("easyshell-agent.service.d.pre-takeover-" + attempt.id);
            assertThat(steps.get(2)).contains("DropInPaths=", "systemctl start easyshell-agent.service");
            assertThat(remote.backupDeleteAttempt).isFalse();
        }
    }

    @Test void failedStopKeepsTheOriginalUnitOverridesAndAgentInPlace() {
        var remote = new Remote();
        remote.existing = true;
        remote.layout = "local";
        remote.failAt = "systemctl stop easyshell-agent.service";
        assertThatThrownBy(() -> installer(remote).execute(boundContext("TAKEOVER")))
                .hasMessage("SYNTHETIC_CHANNEL_INTERRUPTION");
        assertThat(remote.commands).noneMatch(cmd -> cmd.contains("mv -T") || cmd.contains("systemctl disable "));
        assertThat(remote.uploads).isZero();
    }
    @Test void ubuntuAbsentUnitExitOneRequiresSuccessfulNotFoundCorroboration()throws Exception{
        var fresh=new Remote();fresh.unitExit=1;
        assertThat(installer(fresh).execute(context("INSPECT")).status()).isEqualTo("FRESH_INSTALL_ELIGIBLE");
        assertThat(fresh.writes).isZero();assertThat(fresh.uploads).isZero();
        for(String failure:List.of("permission","unsupported","loaded","unknown")){
            var remote=new Remote();remote.unitExit=1;
            if(failure.equals("permission"))remote.loadExit=1;
            if(failure.equals("unsupported"))remote.unitExit=4;
            if(failure.equals("loaded"))remote.loadState="loaded";
            if(failure.equals("unknown"))remote.loadState="";
            assertThatThrownBy(()->installer(remote).execute(context("INSPECT"))).isInstanceOf(ProvisionFailure.class);
            assertThat(remote.writes).isZero();
        }
    }
    @Test void trustRejectionClosesChannelWithoutCommandsOrSecretUpload() {
        for(String kind:List.of("unknown","changed")){
            var remote=new Remote();remote.denyKey=true;
            assertThatThrownBy(()->installer(remote).execute(context("INSTALL"))).hasMessage("HOST_KEY_REJECTED");
            assertThat(remote.closed).isTrue();assertThat(remote.uploads).isZero();assertThat(remote.writes).isZero();
        }
    }
    @Test void freshPublishCreatesPrivateConfigBeforeBytesAndRemovesSecretStaging()throws Exception{
        var remote=new Remote();
        assertThat(installer(remote).execute(context("INSTALL")).status()).isEqualTo("INSTALLED_UNVERIFIED");
        assertThat(remote.privateConfig).isTrue();assertThat(remote.configStaging).isFalse();
        assertThat(remote.unitPublished).isTrue();assertThat(remote.uploads).isEqualTo(3);
        assertThat(lifecycle).hasSize(2);
        assertThat(lifecycle.get(0).prepared()).isNotNull();
        assertThat(lifecycle.get(1).nextLifecycle()).isEqualTo("INSTALLED");
        assertThat(remote.closed).isTrue();
    }
    @Test void freshPublishRetriesTransientAgentServiceVerification() throws Exception {
        var remote=new Remote();remote.verifyFailures=2;
        assertThat(installer(remote).execute(context("INSTALL")).status()).isEqualTo("INSTALLED_UNVERIFIED");
        assertThat(remote.verifyAttempts).isEqualTo(3);
    }

    @Test void legacyManagedInstallUsesOneTimeBootstrapToken() throws Exception {
        var remote=new Remote();
        assertThat(installer(remote).execute(legacyContext("INSTALL")).status()).isEqualTo("INSTALLED_UNVERIFIED");
        assertThat(remote.uploads).isEqualTo(4);
        assertThat(remote.files).contains("/opt/easyshell/state/bootstrap-token");
        String config=new String(remote.uploaded.get("/opt/easyshell/configs/.agent-new"), java.nio.charset.StandardCharsets.UTF_8);
        assertThat(config).contains("bootstrap-token-file: \"/opt/easyshell/state/bootstrap-token\"");
        assertThat(config).doesNotContain("registration-secret");
        assertThat(new String(remote.uploaded.get("/opt/easyshell/state/bootstrap-token"), java.nio.charset.StandardCharsets.UTF_8))
                .isEqualTo("t".repeat(43));
    }

    @Test void boundInstallWritesEnrollmentTokenAndInsecureHttpConfig() throws Exception {
        var remote=new Remote();
        assertThat(installer(remote).execute(boundContext("INSTALL")).status()).isEqualTo("INSTALLED_UNVERIFIED");
        assertThat(remote.uploads).isEqualTo(4);
        assertThat(remote.files).contains("/opt/easyshell/state/enrollment-token");
        String config=new String(remote.uploaded.get("/opt/easyshell/configs/.agent-new"), java.nio.charset.StandardCharsets.UTF_8);
        assertThat(config).contains("auth-mode: bound");
        assertThat(config).contains("generation: 3");
        assertThat(config).contains("allow-insecure-http: true");
        assertThat(config).contains("enrollment-token-file: \"/opt/easyshell/state/enrollment-token\"");
        assertThat(config).doesNotContain("registration-secret");
        assertThat(new String(remote.uploaded.get("/opt/easyshell/state/enrollment-token"), java.nio.charset.StandardCharsets.UTF_8))
                .isEqualTo("e".repeat(43));
    }

    @Test void unitCollisionAndChannelInterruptNeverPromoteManagedLifecycle() {
        var collision=new Remote();collision.unitPublished=true;
        assertThatThrownBy(()->installer(collision).execute(context("INSTALL"))).hasMessage("REQUIRED_REMOTE_STEP_FAILED");
        assertThat(lifecycle).hasSize(1);assertThat(lifecycle.get(0).nextLifecycle()).isEqualTo("PREPARED");
        lifecycle.clear();
        var interrupted=new Remote();interrupted.failAt="systemctl start";
        var context=context("INSTALL");
        assertThatThrownBy(()->installer(interrupted).execute(context)).hasMessage("SYNTHETIC_CHANNEL_INTERRUPTION");
        assertThat(context.mutated()).isTrue();assertThat(interrupted.closed).isTrue();
        assertThat(lifecycle).hasSize(1);
    }
    @Test void cancellationBeforeResourceRegistrationClosesNewResourceAndBudgetIsMilliseconds(){
        var context=context("INSPECT");assertThat(context.budget(10000)).isBetween(9000,10000);
        context.cancel();var closed=new java.util.concurrent.atomic.AtomicBoolean();
        context.registerCloser(()->closed.set(true));assertThat(closed).isTrue();
        assertThatThrownBy(context::beforeMutation).hasMessage("ATTEMPT_CANCELLED_OR_EXPIRED");
        assertThat(context.mutated()).isFalse();
    }

    @Test void conclusivelyStoppedManagedServiceCanUninstallAndRemovesAllSecretNames()throws Exception{
        var remote=new Remote();remote.existing=true;remote.stopped=true;remote.configStaging=true;
        var result = managedInstaller(remote).execute(context("UNINSTALL"));
        assertThat(result.status()).isEqualTo("UNINSTALLED");
        assertThat(result.code()).isEqualTo("UNINSTALLED_WITH_RETAINED_RESIDUALS");
        assertThat(remote.recursiveDelete).isFalse();
        assertThat(remote.configStaging).isFalse();
        assertThat(lifecycle).extracting(AttemptContext.ManagedChange::nextLifecycle).containsExactly("OPERATING","UNINSTALLED_RESIDUALS");
    }

    @Test void uninstallStopsACrashLoopAndArchivesEditedPrivateConfig() throws Exception {
        var remote = driftedConfigRemote(false);
        var attempt = context("UNINSTALL");
        var result = managedInstaller(remote).execute(attempt);
        assertThat(result.status()).isEqualTo("UNINSTALLED");
        assertThat(result.code()).isEqualTo("UNINSTALLED_WITH_RETAINED_RESIDUALS");
        assertThat(remote.stopped).isTrue();
        assertThat(remote.commands).anySatisfy(command -> assertThat(command)
                .contains("systemctl stop easyshell-agent.service", "test \"$pid\" = 0", "sha256sum /proc/$pid/exe"));
        assertThat(remote.commands).anySatisfy(command -> assertThat(command)
                .contains("mv -T -- /opt/easyshell/configs/agent.yaml /opt/easyshell.uninstalled-config-" + attempt.id + "/agent.yaml",
                          "0:600:1", "f".repeat(64), "mkdir -m 700"));
        assertThat(remote.commands).noneMatch(command -> command.contains("unlink -- /opt/easyshell/configs/agent.yaml"));
    }

    @Test void uninstallArchivesTheConfigEvenWhenReinstallAlreadyRecordedItsHash() throws Exception {
        var remote = new Remote(); remote.existing = true; remote.stopped = true;
        assertThat(managedInstaller(remote).execute(context("UNINSTALL")).status()).isEqualTo("UNINSTALLED");
        assertThat(remote.commands).anySatisfy(command -> assertThat(command)
                .contains("mv -T -- /opt/easyshell/configs/agent.yaml", "d".repeat(64), "0:600:1"));
        assertThat(remote.commands).noneMatch(command -> command.contains("unlink -- /opt/easyshell/configs/agent.yaml"));
    }

    @Test void uninstallRefusesToTouchAnUnprovenConfigOrService() {
        for (var remote : List.of(driftedConfigRemote(true), new Remote() {
            @Override
            public Reply command(String cmd, int timeout, AttemptContext context) {
                if (cmd.contains("-p FragmentPath")) return new Reply(1, "");
                return super.command(cmd, timeout, context);
            }
        })) {
            remote.existing = true;
            var attempt = context("UNINSTALL");
            assertThatThrownBy(() -> managedInstaller(remote).execute(attempt)).isInstanceOf(ProvisionFailure.class);
            assertThat(attempt.mutated()).isFalse();
            assertThat(remote.commands).noneMatch(command -> command.contains("systemctl stop") || command.contains("mv -T --"));
        }
    }

    private Remote driftedConfigRemote(boolean unsafeConfig) {
        var remote = new Remote() {
            @Override
            public Reply command(String cmd, int timeout, AttemptContext context) {
                if (cmd.contains("sha256sum -- /opt/easyshell/configs/agent.yaml")) {
                    return new Reply(unsafeConfig ? 1 : 0, unsafeConfig ? "" : "f".repeat(64));
                }
                if (cmd.contains("sha256sum /opt/easyshell/configs/agent.yaml") && cmd.contains("d".repeat(64))) {
                    return new Reply(1, "");
                }
                if (cmd.contains("systemctl stop easyshell-agent.service")) stopped = true;
                return super.command(cmd, timeout, context);
            }
        };
        remote.existing = true;
        return remote;
    }

    private JschHostProvisionTransport managedInstaller(Remote remote) {
        var db=mock(JdbcTemplate.class);
        var install=new HashMap<String,Object>();
        install.put("id",UUID.randomUUID().toString());install.put("revision",2L);
        install.put("install_nonce","c".repeat(64));install.put("host_key_sha256","a".repeat(64));
        install.put("binary_sha256","b".repeat(64));install.put("config_sha256","d".repeat(64));install.put("unit_sha256","e".repeat(64));
        when(db.queryForList(anyString(),anyString(),anyLong())).thenReturn(List.of(install));
        return new JschHostProvisionTransport(mock(CryptoUtils.class),artifacts,settings,db,new ObjectMapper(),c->remote);
    }
}
