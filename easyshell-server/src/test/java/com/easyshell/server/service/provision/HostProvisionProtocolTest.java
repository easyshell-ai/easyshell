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
        boolean existing,closed,denyKey,privateConfig,unitPublished,configStaging,stopped;
        boolean takeoverMoved,unsupportedLayout;
        String backupRoot,backupUnit;
        int writes,uploads,links,verifyFailures,verifyAttempts;
        String failAt;
        int unitExit;
        int loadExit;
        String loadState="not-found";
        final Set<String> files=new HashSet<>();
        final Map<String,byte[]> uploaded=new HashMap<>();
        public void connect(int timeout){if(denyKey)throw new IllegalStateException("HOST_KEY_REJECTED");}
        public String hostKeySha256(){return "a".repeat(64);}
        public Reply command(String cmd,int timeout,AttemptContext context){
            if(closed)throw new IllegalStateException("CLOSED");
            if(timeout<=0||timeout>90000)throw new AssertionError("Invalid millisecond budget");
            if(failAt!=null&&cmd.contains(failAt))throw new IllegalStateException("SYNTHETIC_CHANNEL_INTERRUPTION");
            if(cmd.contains("systemctl is-active --quiet easyshell-agent.service") && cmd.contains("sha256sum /proc/$pid/exe")){
                verifyAttempts++;
                if(verifyFailures>0){verifyFailures--;return new Reply(1,"");}
            }
            if(cmd.contains("printf unsupported; else printf clear; fi"))return new Reply(0,unsupportedLayout?"unsupported":"clear");
            if(cmd.contains("stat -c %u:%a /opt/easyshell/easyshell-agent") || cmd.contains("Description=EasyShell Agent"))return new Reply(existing?0:1,"");
            if(cmd.contains("test ! -e /opt/easyshell.pre-takeover-"))return new Reply(0,"");
            if(cmd.contains("systemctl stop easyshell-agent.service || true") && cmd.contains("for proc in /proc/")){stopped=true;return new Reply(0,"");}
            if(cmd.contains("mv -T -- /opt/easyshell ") && cmd.contains(".pre-takeover-")){
                int at=cmd.indexOf("mv -T -- /opt/easyshell ");
                takeoverMoved=true;backupRoot=cmd.substring(cmd.indexOf("/opt/easyshell.pre-takeover-",at),cmd.indexOf(";",at)).trim();existing=false;return new Reply(0,"");
            }
            if(cmd.equals("uname -m"))return new Reply(0,"x86_64");
            if(cmd.startsWith("systemctl show -p ActiveState easyshell-agent.service"))return new Reply(0,stopped?"inactive":"active");
            if(cmd.startsWith("systemctl list-unit-files"))return new Reply(unitExit,existing?"easyshell-agent.service enabled":"");
            if(cmd.startsWith("systemctl show -p LoadState easyshell-agent.service"))return new Reply(loadExit,loadState);
            if(cmd.startsWith("if test -e /opt/easyshell"))return new Reply(0,existing?"existing":"absent");
            if(cmd.startsWith("pgrep -x"))return new Reply(existing?0:1,"");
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
    @Test void takeoverMovesExistingInstallationAsideBeforeFreshInstall()throws Exception{
        var remote=new Remote();remote.existing=true;
        var context=context("TAKEOVER");
        assertThat(installer(remote).execute(context).status()).isEqualTo("INSTALLED_UNVERIFIED");
        assertThat(remote.takeoverMoved).isTrue();
        assertThat(remote.backupRoot).startsWith("/opt/easyshell.pre-takeover-");
        assertThat(context.mutated()).isTrue();
        assertThat(lifecycle).hasSize(2);assertThat(lifecycle.get(0).prepared()).isNotNull();
    }
    @Test void takeoverRefusesUnsupportedLayoutBeforeMutation()throws Exception{
        var remote=new Remote();remote.existing=true;remote.unsupportedLayout=true;
        var context=context("TAKEOVER");
        assertThatThrownBy(()->installer(remote).execute(context)).isInstanceOf(ProvisionFailure.class)
                .hasMessage("TAKEOVER_UNSUPPORTED_INSTALLATION");
        assertThat(context.mutated()).isFalse();assertThat(remote.writes).isZero();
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
        var db=mock(JdbcTemplate.class);
        var install=new HashMap<String,Object>();
        install.put("id",UUID.randomUUID().toString());install.put("revision",2L);
        install.put("install_nonce","c".repeat(64));install.put("host_key_sha256","a".repeat(64));
        install.put("binary_sha256","b".repeat(64));install.put("config_sha256","d".repeat(64));install.put("unit_sha256","e".repeat(64));
        when(db.queryForList(anyString(),anyString(),anyLong())).thenReturn(List.of(install));
        var transport=new JschHostProvisionTransport(mock(CryptoUtils.class),artifacts,settings,db,new ObjectMapper(),c->remote);
        assertThat(transport.execute(context("UNINSTALL")).status()).isEqualTo("UNINSTALLED");
        assertThat(remote.configStaging).isFalse();
        assertThat(lifecycle).extracting(AttemptContext.ManagedChange::nextLifecycle).containsExactly("OPERATING","UNINSTALLED_RESIDUALS");
        verify(db,never()).update(anyString(),any(Object[].class));
    }
}
