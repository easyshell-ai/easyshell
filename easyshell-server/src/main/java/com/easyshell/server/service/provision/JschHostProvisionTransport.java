package com.easyshell.server.service.provision;

import com.easyshell.server.util.CryptoUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jcraft.jsch.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

/** Fresh-only installer and read-only inspector. Never adopts a pre-existing installation. */
@Component
public class JschHostProvisionTransport implements HostProvisionTransport {
    static final String ROOT="/opt/easyshell";
    static final String UNIT="/etc/systemd/system/easyshell-agent.service";
    private final CryptoUtils crypto;
    private final HostAgentArtifacts artifacts;
    private final HostProvisionSettings settings;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final java.util.function.Function<AttemptContext,ProvisionSshConnection> connections;
    @org.springframework.beans.factory.annotation.Autowired
    public JschHostProvisionTransport(CryptoUtils crypto,HostAgentArtifacts artifacts,HostProvisionSettings settings,JdbcTemplate jdbc,ObjectMapper json){
        this.crypto=crypto;this.artifacts=artifacts;this.settings=settings;this.jdbc=jdbc;this.json=json;
        this.connections=this::connection;
    }
    JschHostProvisionTransport(CryptoUtils crypto,HostAgentArtifacts artifacts,HostProvisionSettings settings,JdbcTemplate jdbc,ObjectMapper json,
                               java.util.function.Function<AttemptContext,ProvisionSshConnection> connections){
        this.crypto=crypto;this.artifacts=artifacts;this.settings=settings;this.jdbc=jdbc;this.json=json;this.connections=connections;
    }

    /**
     * Executes a server-generated lifecycle command over the already trusted managed SSH
     * channel. This is used only for managed hosts with an installed credential; output is
     * bounded and never contains credentials.
     */
    public String runShell(AttemptContext context, String command, int timeoutMillis) throws Exception {
        if (command == null || command.isBlank()) throw new IllegalArgumentException("COMMAND_REQUIRED");
        HostProvisionSettings.validate(context.settings, false);
        try (ProvisionSshConnection session = connections.apply(context)) {
            context.registerCloser(session::close);
            context.step("CONNECTING");
            session.connect(context.budget(20000));
            context.step("INSTALLING");
            var reply = session.command(command, context.budget(timeoutMillis), context);
            if (reply.exit() != 0) throw new IllegalStateException("MANAGED_COMMAND_FAILED");
            return reply.output();
        }
    }

    @Override public Result execute(AttemptContext context) throws Exception {
        context.step("PREFLIGHT");
        boolean inspect=context.operation.equals("INSPECT");
        boolean takeover=context.operation.equals("TAKEOVER");
        boolean needsArtifact=!inspect&&!context.operation.equals("UNINSTALL");
        boolean bound=context.bootstrap!=null;
        HostProvisionSettings.validate(context.settings,context.operation.equals("INSTALL")||takeover,bound);
        HostAgentArtifacts.Binary binary=null;
        // HTTP is allowed for both legacy and bound with the UI's transport warning;
        // bound identity still pins the advertised origin. No silent HTTPS-only split.
        if(needsArtifact){binary=artifacts.load(context.settings,"amd64");}
        try (ProvisionSshConnection session=connections.apply(context)) {
            context.registerCloser(session::close);
            context.step("CONNECTING"); session.connect(context.budget(20000));
            String hostKey=session.hostKeySha256();
            context.step("CHECKING_TARGET");
            String arch=required(session,context,"uname -m",10000).trim();
            arch=switch(arch){case "x86_64","amd64"->"amd64";case "aarch64","arm64"->"arm64";default->throw new IllegalStateException("UNSUPPORTED_ARCHITECTURE");};
            required(session,context,"test \"$(id -u)\" = 0 && test \"$(uname -s)\" = Linux && test -d /run/systemd/system && test \"$(ps -p 1 -o comm= | tr -d ' ')\" = systemd && test -d /opt && test ! -L /opt && test -d /etc/systemd/system && test ! -L /etc/systemd/system && command -v systemctl >/dev/null && command -v sha256sum >/dev/null && command -v readlink >/dev/null && command -v pgrep >/dev/null && command -v stat >/dev/null",10000);
            if(context.operation.equals("REINSTALL")||context.operation.equals("UNINSTALL")){
                if(needsArtifact&&!arch.equals("amd64"))binary=artifacts.load(context.settings,arch);
                return managed(session,context,hostKey,binary);
            }
            boolean existing=existing(session,context);
            if(inspect)return new Result(existing?"EXISTING_INSTALLATION":"FRESH_INSTALL_ELIGIBLE","READ_ONLY_INSPECTION_COMPLETE");
            if(takeover){
                if(existing)takeoverExisting(session,context);
                if(existing(session,context))throw new ProvisionFailure("TAKEOVER_INCOMPLETE");
            }else if(existing)return new Result("BLOCKED_EXISTING_INSTALLATION","EXISTING_INSTALLATION");
            if(!arch.equals("amd64"))binary=artifacts.load(context.settings,arch);
            String installId=UUID.randomUUID().toString();
            String nonce=UUID.randomUUID().toString().replace("-","")+UUID.randomUUID().toString().replace("-","");
            String agentId=bound?context.bootstrap.agentId():"ag_"+UUID.randomUUID().toString().replace("-","");
            byte[] enrollmentToken=bound?context.bootstrap.enrollmentToken().getBytes(StandardCharsets.US_ASCII):null;
            byte[] config=bound?boundConfig(context,agentId):config(context,agentId,nonce);
            byte[] unit=unit().getBytes(StandardCharsets.UTF_8);
            prepareRecord(context,installId,nonce,agentId,arch,hostKey,binary.sha256(),HostAgentArtifacts.sha(config),HostAgentArtifacts.sha(unit));
            // Repeat read-only guard immediately before the exclusive mkdir; no existing path is removed.
            if(existing(session,context))return new Result("BLOCKED_EXISTING_INSTALLATION","EXISTING_INSTALLATION");
            context.beforeMutation();
            required(session,context,parents(false)+" && umask 077 && mkdir -m 700 -- "+ROOT+" && mkdir -m 700 -- "+ROOT+"/configs && mkdir -m 700 -- "+ROOT+"/state"
                    +(bound?" && mkdir -m 700 -- "+ROOT+"/identity":"")
                    +" && (set -C; printf '%s' '"+nonce+"' > "+ROOT+"/.install-marker)",10000);
            String guard=guard(nonce);
            context.step("UPLOADING");
            upload(session,context,guard,binary.bytes(),ROOT+"/.binary-new", "700");
            upload(session,context,guard,config,ROOT+"/configs/.agent-new", "600");
            if(bound)upload(session,context,guard,enrollmentToken,ROOT+"/state/enrollment-token","600");
            String unitStage=unitStage(installId);
            required(session,context,guard+" && "+parents(false)+" && mkdir -m 700 -- "+unitStage,10000);
            upload(session,context,guard+" && "+directoryProof(unitStage,"700"),unit,unitStage+"/unit", "600");
            required(session,context,guard+" && "+parents(false)+" && test \"$(sha256sum "+ROOT+"/.binary-new | cut -d' ' -f1)\" = '"+binary.sha256()+"' && ln -T -- "+ROOT+"/.binary-new "+ROOT+"/easyshell-agent && ln -T -- "+ROOT+"/configs/.agent-new "+ROOT+"/configs/agent.yaml && ln -T -- "+unitStage+"/unit "+UNIT,30000);
            // Remove every temporary config link before reporting installation completion.
            required(session,context,guard+fileProof(ROOT+"/configs/.agent-new",HostAgentArtifacts.sha(config),"600")
                    +fileProof(ROOT+"/.binary-new",binary.sha256(),"700")+" && unlink -- "+ROOT+"/configs/.agent-new && unlink -- "+ROOT+"/.binary-new && "+parents(false)
                    +fileProof(unitStage+"/unit",HostAgentArtifacts.sha(unit),"600")+" && unlink -- "+unitStage+"/unit && rmdir -- "+unitStage,10000);
            context.step("STARTING");
            required(session,context,guard+fileProof(ROOT+"/easyshell-agent",binary.sha256(),"700")
                    +fileProof(ROOT+"/configs/agent.yaml",HostAgentArtifacts.sha(config),"600")+fileProof(UNIT,HostAgentArtifacts.sha(unit),"600")
                    +(bound?fileProof(ROOT+"/state/enrollment-token",HostAgentArtifacts.sha(enrollmentToken),"600"):"")
                    +" && "+parents(true)+" && systemctl daemon-reload && systemctl enable easyshell-agent.service && systemctl start easyshell-agent.service",30000);
            verifyService(session,context,nonce,binary.sha256());
            context.managed(new AttemptContext.ManagedChange(installId,1,"PREPARED","INSTALLED",null,null));
            return new Result("INSTALLED_UNVERIFIED","LOCAL_SERVICE_VERIFIED_REGISTRATION_UNBOUND");
        }
    }

    /**
     * Explicit, operator-confirmed takeover of an unmanaged EasyShell installation.
     * Only an EasyShell-shaped installation is touched. The old service is stopped and
     * disabled, then its files and unit are moved aside (never deleted) before a fresh
     * installation starts. The backup path is deterministic for the attempt.
     */
    private void takeoverExisting(ProvisionSshConnection session,AttemptContext c)throws Exception {
        String id=c.id;
        if(id==null||!id.matches("[a-f0-9-]{36}"))throw new IllegalArgumentException("INVALID_ATTEMPT_ID");
        String backupRoot="/opt/easyshell.pre-takeover-"+id;
        String backupUnit=UNIT+".pre-takeover-"+id;
        String enable="/etc/systemd/system/multi-user.target.wants/easyshell-agent.service";
        // Legacy init scripts and drop-ins make ownership ambiguous. Refuse instead of guessing.
        var unsupported=command(session,c,"if test -e /etc/init.d/easyshell-agent || test -L /etc/init.d/easyshell-agent"
                +" || test -e /etc/systemd/system/easyshell-agent.service.d || test -L /etc/systemd/system/easyshell-agent.service.d"
                +"; then printf unsupported; else printf clear; fi",10000);
        if(unsupported.exit()!=0)throw new IllegalStateException("INSPECTION_FAILED");
        if(!"clear".equals(unsupported.output().trim()))throw new ProvisionFailure("TAKEOVER_UNSUPPORTED_INSTALLATION");
        // A managed uninstall intentionally retains /opt/easyshell residuals. Takeover must
        // accept a residual directory without the binary/config; otherwise an uninstalled
        // host can never be re-added. If the binary/config exist, validate their shape.
        String rootProof="if test -e "+ROOT+" || test -L "+ROOT+"; then test -d "+ROOT+" && test ! -L "+ROOT
                +" && test \"$(stat -c %u:%a "+ROOT+")\" = 0:700"
                +" && { test ! -e "+ROOT+"/easyshell-agent || { test -f "+ROOT+"/easyshell-agent"
                +" && test ! -L "+ROOT+"/easyshell-agent"
                +" && test \"$(stat -c %u:%a "+ROOT+"/easyshell-agent)\" = 0:700; }; }"
                +" && { test ! -e "+ROOT+"/configs/agent.yaml || { test -f "+ROOT+"/configs/agent.yaml"
                +" && test ! -L "+ROOT+"/configs/agent.yaml; }; }; fi";
        String unitProof="if test -e "+UNIT+" || test -L "+UNIT+"; then test -f "+UNIT+" && test ! -L "+UNIT
                +" && test \"$(stat -c %u "+UNIT+")\" = 0"
                +" && grep -qx 'Description=EasyShell Agent' "+UNIT
                +" && grep -qx 'ExecStart=/opt/easyshell/easyshell-agent --config /opt/easyshell/configs/agent.yaml' "+UNIT+"; fi";
        var shape=command(session,c,rootProof+" && "+unitProof,10000);
        if(shape.exit()!=0)throw new ProvisionFailure("TAKEOVER_UNSUPPORTED_INSTALLATION");
        required(session,c,"test ! -e "+backupRoot+" && test ! -L "+backupRoot
                +" && test ! -e "+backupUnit+" && test ! -L "+backupUnit,10000);
        c.beforeMutation();
        required(session,c,"if systemctl list-unit-files --no-legend --no-pager easyshell-agent.service | grep -q .; then systemctl stop easyshell-agent.service || true; systemctl disable easyshell-agent.service >/dev/null 2>&1 || true; fi"
                +" && pid="+sdValue("MainPID")+" && { test -z \"$pid\" || test \"$pid\" = 0; }"
                +" && "+noOwnedProcess(),30000);
        required(session,c,"if test -L "+enable+"; then test \"$(readlink "+enable+")\" = "+UNIT+" && unlink -- "+enable
                +"; elif test -e "+enable+"; then exit 1; fi"
                +" && if test -e "+ROOT+" || test -L "+ROOT+"; then mv -T -- "+ROOT+" "+backupRoot+"; fi"
                +" && if test -e "+UNIT+" || test -L "+UNIT+"; then mv -T -- "+UNIT+" "+backupUnit+"; fi"
                +" && systemctl daemon-reload",30000);
        if(existing(session,c))throw new ProvisionFailure("TAKEOVER_INCOMPLETE");
    }

    private Result managed(ProvisionSshConnection session,AttemptContext c,String key,HostAgentArtifacts.Binary binary)throws Exception {
        var rows=jdbc.queryForList("SELECT i.*,a.artifact_sha256 FROM host_managed_install i JOIN host_provision_attempt a ON a.managed_install_id=i.id WHERE a.id=? AND i.credential_id=? AND i.lifecycle='INSTALLED'",c.id,c.credentialId);
        if(rows.size()!=1)throw new IllegalStateException("PROVEN_MANAGED_INSTALL_REQUIRED");
        var install=rows.get(0);
        String installedKey=(String)install.get("host_key_sha256");
        if(installedKey==null||installedKey.isBlank()){
            // An explicit operator reset clears both pins. Re-pin the proven managed
            // row only after the connection itself was accepted against the credential.
            int pinned=jdbc.update("UPDATE host_managed_install SET host_key_sha256=? WHERE id=? AND (host_key_sha256 IS NULL OR host_key_sha256='')",key,install.get("id"));
            if(pinned!=1)throw new IllegalStateException("MANAGED_HOST_KEY_CHANGED");
        }else if(!key.equalsIgnoreCase(installedKey))throw new IllegalStateException("MANAGED_HOST_KEY_CHANGED");
        String nonce=(String)install.get("install_nonce");
        String oldSha=(String)install.get("binary_sha256");
        if(c.operation.equals("REINSTALL")&&!binary.sha256().equals(install.get("artifact_sha256")))throw new IllegalStateException("CONFIRMED_ARTIFACT_CHANGED");
        String proof=guard(nonce)+" && "+parents(true)+" && "+directoryProof(ROOT+"/configs","700")
                + fileProof(ROOT+"/easyshell-agent",oldSha,"700")+fileProof(ROOT+"/configs/agent.yaml",(String)install.get("config_sha256"),"600")
                +fileProof(UNIT,(String)install.get("unit_sha256"),"600")
                +" && test \""+sdValue("FragmentPath")+"\" = "+UNIT
                +" && test -z \""+sdValue("DropInPaths")+"\"";
        required(session,c,proof,10000);
        boolean active=activeOrProvenStopped(session,c,nonce,oldSha);
        // Persistent remote claim is intentionally not reclaimed after uncertainty.
        c.beforeMutation();
        required(session,c,proof+" && mkdir -m 700 -- "+ROOT+"/.operation-lock",10000);
        long revision=((Number)install.get("revision")).longValue();
        c.managed(new AttemptContext.ManagedChange((String)install.get("id"),revision,"INSTALLED","OPERATING",null,null));
        String owned=proof+" && test -d "+ROOT+"/.operation-lock && test ! -L "+ROOT+"/.operation-lock";
        if(c.operation.equals("REINSTALL")){
            String staged=ROOT+"/.replacement-"+c.id;
            upload(session,c,owned,binary.bytes(),staged,"700");
            required(session,c,owned+" && ln -T -- "+ROOT+"/easyshell-agent "+ROOT+"/.backup-"+c.id,10000);
            if(active)stopExact(session,c,owned);else proveStopped(session,c,owned);
            // Replacement is explicitly confirmed; fresh publication remains no-clobber.
            required(session,c,owned+" && test \"$(sha256sum "+staged+" | cut -d' ' -f1)\" = '"+binary.sha256()+"' && mv -T -- "+staged+" "+ROOT+"/easyshell-agent && systemctl start easyshell-agent.service",30000);
            verifyService(session,c,nonce,binary.sha256());
            required(session,c,guard(nonce)+" && rmdir -- "+ROOT+"/.operation-lock",10000);
            c.managed(new AttemptContext.ManagedChange((String)install.get("id"),revision+1,"OPERATING","INSTALLED",binary.sha256(),null));
            return new Result("INSTALLED_UNVERIFIED","REINSTALL_LOCALLY_VERIFIED");
        }
        if(active)stopExact(session,c,owned);else proveStopped(session,c,owned);
        String enable="/etc/systemd/system/multi-user.target.wants/easyshell-agent.service";
        required(session,c,owned+" && "+parents(true)+" && if test -L "+enable+"; then test \"$(readlink "+enable+")\" = "+UNIT+" && unlink -- "+enable+"; elif test -e "+enable+"; then exit 1; fi",10000);
        // Compatibility with interrupted/earlier staging: never leave another owned secret link.
        optionalUnlink(session,c,nonce,ROOT+"/configs/.agent-new",(String)install.get("config_sha256"),"600");
        // Each file is individually revalidated. No recursive removal and no symlink following.
        for(var entry:List.of(new String[]{ROOT+"/easyshell-agent",oldSha,"700"},new String[]{ROOT+"/configs/agent.yaml",(String)install.get("config_sha256"),"600"},new String[]{UNIT,(String)install.get("unit_sha256"),"600"})){
            required(session,c,guard(nonce)+" && "+parents(true)+fileProof(entry[0],entry[1],entry[2])+" && unlink -- "+entry[0],10000);
        }
        required(session,c,guard(nonce)+" && systemctl daemon-reload && rmdir -- "+ROOT+"/.operation-lock",10000);
        // Token and bound-private-key state must not survive a managed uninstall. Every
        // path is fixed and explicitly checked as a real directory, never a symlink.
        for (String directory : List.of(ROOT + "/state", ROOT + "/identity")) {
            required(session, c, guard(nonce) + " && if test -e " + directory + " || test -L " + directory
                    + "; then test -d " + directory + " && test ! -L " + directory
                    + " && rm -rf -- " + directory + "; fi", 10000);
        }
        // Leave no /opt/easyshell behind: a successful uninstall must make a later add a
        // genuine fresh install, not another EXISTING_INSTALLATION/takeover dead end.
        // Retain the remaining tree outside the managed root for recovery/audit.
        String retiredRoot = "/opt/easyshell.uninstalled-" + c.id;
        required(session, c, guard(nonce) + " && if test -e " + ROOT + " || test -L " + ROOT
                + "; then test -d " + ROOT + " && test ! -L " + ROOT
                + " && test ! -e " + retiredRoot + " && test ! -L " + retiredRoot
                + " && mv -T -- " + ROOT + " " + retiredRoot + "; fi", 10000);
        c.managed(new AttemptContext.ManagedChange((String)install.get("id"),revision+1,"OPERATING","UNINSTALLED_RESIDUALS",null,null));
        // Staging and diagnostics are preserved at /opt/easyshell.uninstalled-<attempt>;
        // the managed root itself is gone, so the next add follows the fresh path.
        return new Result("UNINSTALLED","UNINSTALLED_WITH_RETAINED_BACKUP");
    }

    /** systemd < 230 (for example CentOS 7) does not support {@code systemctl show --value}. */
    static String sdShow(String property){
        if(property==null||!property.matches("[A-Za-z]+"))throw new IllegalArgumentException("INVALID_SYSTEMD_PROPERTY");
        return "systemctl show -p "+property+" easyshell-agent.service 2>/dev/null | sed -n 's/^"+property+"=//p' | head -n1";
    }
    static String sdValue(String property){return "$("+sdShow(property)+")";}

    private String fileProof(String path,String hash,String mode){
        if(!hash.matches("[a-f0-9]{64}"))throw new IllegalStateException("INVALID_MANAGED_DIGEST");
        return " && test -f "+path+" && test ! -L "+path+" && test \"$(stat -c %u:%a "+path+")\" = 0:"+mode+" && test \"$(sha256sum "+path+" | cut -d' ' -f1)\" = '"+hash+"'";
    }
    private static String unitStage(String installId){
        if(!installId.matches("[a-f0-9-]{36}"))throw new IllegalArgumentException("INVALID_INSTALL_ID");
        return "/etc/systemd/system/.easyshell-stage-"+installId;
    }
    private static String directoryProof(String path,String mode){
        return "test -d "+path+" && test ! -L "+path+" && test \"$(stat -c %u:%a "+path+")\" = 0:"+mode;
    }
    static String parents(boolean wants){
        var checks=new ArrayList<String>();
        for(String path:List.of("/","/opt","/etc","/etc/systemd","/etc/systemd/system"))
            checks.add("test -d "+path+" && test ! -L "+path+" && test \"$(stat -c %u "+path+")\" = 0 && test $((0$(stat -c %a "+path+") & 022)) -eq 0");
        if(wants)checks.add("if test -e /etc/systemd/system/multi-user.target.wants || test -L /etc/systemd/system/multi-user.target.wants; then test -d /etc/systemd/system/multi-user.target.wants && test ! -L /etc/systemd/system/multi-user.target.wants && test \"$(stat -c %u /etc/systemd/system/multi-user.target.wants)\" = 0 && test $((0$(stat -c %a /etc/systemd/system/multi-user.target.wants) & 022)) -eq 0; else true; fi");
        return String.join(" && ",checks);
    }
    private void optionalUnlink(ProvisionSshConnection s,AttemptContext c,String nonce,String path,String digest,String mode)throws Exception{
        required(s,c,guard(nonce)+" && "+parents(true)+" && if test -e "+path+" || test -L "+path+"; then true"+fileProof(path,digest,mode)+" && unlink -- "+path+"; fi",10000);
    }
    private boolean activeOrProvenStopped(ProvisionSshConnection s,AttemptContext c,String nonce,String sha)throws Exception {
        String state=required(s,c,sdShow("ActiveState"),10000).trim();
        if(state.equals("active")){verifyService(s,c,nonce,sha);return true;}
        if(!Set.of("inactive","failed").contains(state))throw new IllegalStateException("SERVICE_STATE_AMBIGUOUS");
        proveStopped(s,c,guard(nonce));return false;
    }
    private void proveStopped(ProvisionSshConnection s,AttemptContext c,String proof)throws Exception {
        required(s,c,proof+" && test \""+sdValue("MainPID")+"\" = 0 && state="+sdValue("ActiveState")+" && { test \"$state\" = inactive || test \"$state\" = failed; } && "+noOwnedProcess(),10000);
    }
    static String noOwnedProcess(){
        // exe is legitimately absent for kernel threads and zombies. Inspect the kernel PF_KTHREAD
        // flag/state; unreadable live userspace remains ambiguous and blocks mutation.
        return "test -d /proc/1 && for proc in /proc/[0-9]*; do p=$proc/exe; target=$(readlink \"$p\" 2>/dev/null) || { test ! -d \"$proc\" && continue; statline=$(cat \"$proc/stat\" 2>/dev/null) || { test ! -d \"$proc\" && continue; exit 1; }; tail=${statline##*) }; set -- $tail; test $# -ge 7 || exit 1; state=$1; shift 6; flags=$1; case \"$flags\" in ''|*[!0-9]*) exit 1;; esac; if test \"$state\" = Z || test $((flags & 2097152)) -ne 0; then continue; fi; exit 1; }; case \"$target\" in /opt/easyshell/easyshell-agent|'/opt/easyshell/easyshell-agent (deleted)') exit 1;; esac; done";
    }
    private void stopExact(ProvisionSshConnection session,AttemptContext c,String proof)throws Exception {
        required(session,c,proof+" && oldpid="+sdValue("MainPID")+" && test \"$oldpid\" -gt 1 && systemctl stop easyshell-agent.service && test \""+sdValue("MainPID")+"\" = 0 && ! systemctl is-active --quiet easyshell-agent.service && ! kill -0 \"$oldpid\" 2>/dev/null",30000);
        proveStopped(session,c,proof);
    }

    private boolean existing(ProvisionSshConnection session,AttemptContext c)throws Exception {
        // Inspection ambiguity is an exception, never a fresh result. Query systemd separately.
        var units=command(session,c,"systemctl list-unit-files --no-legend --no-pager easyshell-agent.service",10000);
        if(units.exit()!=0){
            // Ubuntu/systemd returns 1 for no matching files. Accept only that exact empty
            // result corroborated by a successful, explicit not-found LoadState query.
            if(units.exit()!=1 || !units.output().isBlank())throw new ProvisionFailure("UNIT_INSPECTION_FAILED");
            var load=command(session,c,sdShow("LoadState"),10000);
            if(load.exit()!=0 || !load.output().trim().equals("not-found"))throw new ProvisionFailure("UNIT_ABSENCE_NOT_PROVEN");
        }
        var paths=command(session,c,"if test -e "+ROOT+" || test -L "+ROOT+" || test -e "+UNIT+" || test -L "+UNIT+" || test -e /etc/init.d/easyshell-agent || test -L /etc/init.d/easyshell-agent || test -e /etc/systemd/system/easyshell-agent.service.d || test -L /etc/systemd/system/easyshell-agent.service.d || test -e /etc/systemd/system/multi-user.target.wants/easyshell-agent.service || test -L /etc/systemd/system/multi-user.target.wants/easyshell-agent.service; then printf existing; else printf absent; fi",10000);
        if(paths.exit()!=0)throw new IllegalStateException("INSPECTION_FAILED");
        var processes=command(session,c,"pgrep -x easyshell-agent >/dev/null",10000);
        if(processes.exit()!=0&&processes.exit()!=1)throw new IllegalStateException("INSPECTION_FAILED");
        if(!Set.of("existing","absent").contains(paths.output()))throw new IllegalStateException("INSPECTION_FAILED");
        return !units.output().isBlank()||paths.output().equals("existing")||processes.exit()==0;
    }

    private void prepareRecord(AttemptContext c,String id,String nonce,String agent,String arch,String key,String binary,String config,String unit)throws Exception {
        c.step("CHECKING_TARGET");
        String inventory=json.writeValueAsString(List.of(ROOT+"/.install-marker",ROOT+"/.binary-new",ROOT+"/configs/.agent-new",unitStage(id)+"/unit",ROOT+"/easyshell-agent",ROOT+"/configs/agent.yaml",UNIT));
        var prepared=new HashMap<String,Object>();
        prepared.put("nonce",nonce);prepared.put("agent",agent);prepared.put("arch",arch);prepared.put("key",key);
        prepared.put("binary",binary);prepared.put("config",config);prepared.put("unit",unit);prepared.put("unitPath",UNIT);prepared.put("inventory",inventory);
        c.managed(new AttemptContext.ManagedChange(id,0,null,"PREPARED",null,Map.copyOf(prepared)));
    }

    static String guard(String nonce){
        if(!nonce.matches("[a-f0-9]{64}"))throw new IllegalArgumentException("Invalid install nonce");
        return "test -d "+ROOT+" && test ! -L "+ROOT+" && test \"$(stat -c %u:%a "+ROOT+")\" = 0:700 && test -f "+ROOT+"/.install-marker && test ! -L "+ROOT+"/.install-marker && test \"$(stat -c %u:%a "+ROOT+"/.install-marker)\" = 0:600 && test \"$(cat "+ROOT+"/.install-marker)\" = '"+nonce+"'";
    }

    private void upload(ProvisionSshConnection session,AttemptContext c,String guard,byte[] bytes,String destination,String mode)throws Exception {
        required(session,c,guard+" && umask 077 && (set -C; : > "+destination+") && chmod "+mode+" -- "+destination,10000);
        c.step("UPLOADING");
        session.upload(bytes,destination,c.budget(90000),c);
        required(session,c,guard+" && test ! -L "+destination+" && test \"$(stat -c %a "+destination+")\" = "+mode+" && test \"$(sha256sum "+destination+" | cut -d' ' -f1)\" = '"+HostAgentArtifacts.sha(bytes)+"'",10000);
    }

    private byte[] config(AttemptContext c,String agent,String installationProof)throws Exception {
        // JSON string scalars are valid YAML scalars. Secret bytes travel only through SFTP.
        return ("server:\n  url: "+json.writeValueAsString(c.settings.url)+"\n  registration-secret: "+json.writeValueAsString(c.settings.bootstrap)
                +"\nagent:\n  id: "+json.writeValueAsString(agent)+"\n  installation-proof: "+json.writeValueAsString(installationProof)+"\n  file:\n    enabled: true\n    root: /\n    allow-system-root: true\n    readonly: false\nheartbeat:\n  interval: 30\nmetrics:\n  interval: 60\nlog:\n  level: info\n").getBytes(StandardCharsets.UTF_8);
    }

    private byte[] boundConfig(AttemptContext c,String agent)throws Exception {
        AttemptContext.BoundBootstrap bound=c.bootstrap;
        if(bound==null || bound.enrollmentToken()==null)throw new IllegalStateException("BOUND_ENROLLMENT_REQUIRED");
        // No shared registration secret is written. The private enrollment file is uploaded
        // separately with mode 0600 and is removed by the Agent after a successful bind.
        return ("server:\n  url: "+json.writeValueAsString(bound.serverUrl())
                +"\nagent:\n  id: "+json.writeValueAsString(agent)
                +"\n  auth-mode: bound\n  identity-dir: "+json.writeValueAsString(ROOT+"/identity")
                +"\n  identity-server-url: "+json.writeValueAsString(bound.serverUrl())
                +"\n  generation: "+bound.generation()
                +"\n  enrollment-token-file: "+json.writeValueAsString(ROOT+"/state/enrollment-token")
                +"\n  allow-insecure-http: "+(bound.allowInsecureHttp()?"true":"false")
                +"\n  file:\n    enabled: true\n    root: /\n    allow-system-root: true\n    readonly: false"
                +"\nheartbeat:\n  interval: 30\nmetrics:\n  interval: 60\nlog:\n  level: info\n").getBytes(StandardCharsets.UTF_8);
    }
    static String unit(){return "[Unit]\nDescription=EasyShell Agent\nAfter=network.target\n[Service]\nType=simple\nExecStart=/opt/easyshell/easyshell-agent --config /opt/easyshell/configs/agent.yaml\nWorkingDirectory=/opt/easyshell\nRestart=on-failure\nRestartSec=10\n[Install]\nWantedBy=multi-user.target\n";}

    private void verifyService(ProvisionSshConnection session,AttemptContext c,String nonce,String sha)throws Exception {
        c.step("VERIFYING");
        String probe=guard(nonce)+" && systemctl is-active --quiet easyshell-agent.service && test \""+sdValue("FragmentPath")+"\" = "+UNIT
                +" && test -z \""+sdValue("DropInPaths")+"\" && pid="+sdValue("MainPID")+" && test \"$pid\" -gt 1 && test \"$(readlink /proc/$pid/exe)\" = "+ROOT+"/easyshell-agent && test \"$(sha256sum /proc/$pid/exe | cut -d' ' -f1)\" = '"+sha+"'";
        // The Agent may register, fail transiently and be restarted by systemd
        // (RestartSec=10), or need a moment to execfs. Do not turn that normal
        // startup window into a terminal provision failure.
        long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(60);
        while(true){
            var result=command(session,c,probe,5000);
            if(result.exit()==0)return;
            if(System.nanoTime()>=deadline)throw new ProvisionFailure("AGENT_SERVICE_UNVERIFIED");
            Thread.sleep(1000);
        }
    }

    private String required(ProvisionSshConnection session,AttemptContext c,String command,int budget)throws Exception {
        var result=command(session,c,command,budget);
        if(result.exit()!=0)throw new IllegalStateException("REQUIRED_REMOTE_STEP_FAILED");
        return result.output();
    }
    private ProvisionSshConnection.Reply command(ProvisionSshConnection session,AttemptContext c,String command,int budget)throws Exception {
        return session.command(command,c.budget(budget),c);
    }

    private ProvisionSshConnection connection(AttemptContext context){
        try{
            JSch jsch=new JSch();
            byte[] trust=context.settings.trustBytes();
            HostKeyRepository global=null;
            if(trust.length>0){jsch.setKnownHosts(new ByteArrayInputStream(trust));global=jsch.getHostKeyRepository();}
            PinnedHostKeyRepository pinned=new PinnedHostKeyRepository(storedHostKey(context.credentialId),global);
            String secret=crypto.decrypt(context.encryptedSecret);
            if(context.authType.equals("key"))jsch.addIdentity("provision",secret.getBytes(StandardCharsets.UTF_8),null,null);
            Session session=jsch.getSession(context.username,context.address,context.port);
            if(context.authType.equals("password"))session.setPassword(secret);
            session.setHostKeyRepository(pinned);
            session.setConfig("StrictHostKeyChecking","yes");
            session.setConfig("PreferredAuthentications",context.authType.equals("key")?"publickey":"password,keyboard-interactive");
            session.setTimeout(10000);
            return new ProvisionSshConnection(){
                public void connect(int timeout)throws Exception{
                    try{session.connect(timeout);}
                    catch(JSchException failure){
                        String message=failure.getMessage()==null?"":failure.getMessage();
                        if(message.contains("HostKey")&&(message.contains("changed")||message.contains("reject")))
                            throw new ProvisionFailure("SSH_HOST_KEY_CHANGED");
                        throw failure;
                    }
                    pinHostKey(context,pinned);
                }
                public String hostKeySha256()throws Exception{
                    String seen=pinned.seenSha256();
                    return seen!=null?seen:HostAgentArtifacts.sha(Base64.getDecoder().decode(session.getHostKey().getKey()));
                }
                public Reply command(String command,int timeout,AttemptContext c)throws Exception{return channelCommand(session,c,command,timeout);}
                public void upload(byte[] bytes,String destination,int timeout,AttemptContext c)throws Exception{
                    ChannelSftp channel=(ChannelSftp)session.openChannel("sftp");
                    long until=System.nanoTime()+java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeout);
                    try{
                        channel.connect(Math.min(timeout,20000));
                        channel.put(new ByteArrayInputStream(bytes),destination,new SftpProgressMonitor(){
                            public void init(int op,String src,String dest,long max){}
                            public boolean count(long count){if(System.nanoTime()>=until)return false;try{c.step("UPLOADING");return true;}catch(Exception failed){return false;}}
                            public void end(){}
                        },ChannelSftp.OVERWRITE);
                        if(System.nanoTime()>=until)throw new IllegalStateException("UPLOAD_TIMEOUT");
                    }finally{channel.disconnect();}
                }
                public void close(){session.disconnect();try{jsch.removeAllIdentity();}catch(JSchException ignored){}}
            };
        }catch(ProvisionFailure failure){throw failure;}
        catch(Exception failed){throw new IllegalStateException("SSH_CONFIGURATION_FAILED");}
    }

    /** Reads the credential pin first, then the historical managed-install proof. */
    String storedHostKey(long credentialId){
        try{
            String pinned=jdbc.query("SELECT host_key_sha256 FROM host_credential WHERE id=?",
                    rs->rs.next()?rs.getString(1):null,credentialId);
            if(pinned!=null&&!pinned.isBlank())return pinned;
            var rows=jdbc.queryForList("SELECT host_key_sha256 FROM host_managed_install WHERE credential_id=? AND host_key_sha256 IS NOT NULL ORDER BY created_at DESC,id DESC LIMIT 1",String.class,credentialId);
            return rows.isEmpty()?null:rows.get(0);
        }catch(Exception failed){throw new ProvisionFailure("SSH_HOST_KEY_PIN_READ_FAILED");}
    }

    /** Persists the first accepted key; a concurrent different pin wins as a mismatch. */
    void pinHostKey(AttemptContext context,PinnedHostKeyRepository pinned){
        String seen=pinned.seenSha256();
        if(seen==null)throw new ProvisionFailure("SSH_HOST_KEY_MISSING");
        try{
            String stored=jdbc.query("SELECT host_key_sha256 FROM host_credential WHERE id=?",
                    rs->rs.next()?rs.getString(1):null,context.credentialId);
            if(stored==null||stored.isBlank()){
                int updated=jdbc.update("UPDATE host_credential SET host_key_sha256=? WHERE id=? AND (host_key_sha256 IS NULL OR host_key_sha256='')",seen,context.credentialId);
                if(updated!=1){
                    String current=jdbc.query("SELECT host_key_sha256 FROM host_credential WHERE id=?",
                            rs->rs.next()?rs.getString(1):null,context.credentialId);
                    if(current==null||!seen.equalsIgnoreCase(current))throw new ProvisionFailure("SSH_HOST_KEY_CHANGED");
                }
            }else if(!seen.equalsIgnoreCase(stored)){
                throw new ProvisionFailure("SSH_HOST_KEY_CHANGED");
            }
        }catch(ProvisionFailure failure){throw failure;}
        catch(Exception failed){throw new ProvisionFailure("SSH_HOST_KEY_PERSIST_FAILED");}
    }
    private ProvisionSshConnection.Reply channelCommand(Session session,AttemptContext c,String command,int milliseconds)throws Exception {
        ChannelExec channel=(ChannelExec)session.openChannel("exec");
        BoundedOutput output=new BoundedOutput();
        channel.setCommand(command);channel.setInputStream(null);channel.setOutputStream(output);channel.setErrStream(new BoundedOutput());
        long until=System.nanoTime()+java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(milliseconds);
        try {
            channel.connect(milliseconds);
            while(!channel.isClosed()){
                c.step("CHECKING_TARGET");
                if(System.nanoTime()>=until)throw new IllegalStateException("REMOTE_COMMAND_TIMEOUT");
                Thread.sleep(50);
            }
            return new ProvisionSshConnection.Reply(channel.getExitStatus(),output.toString(StandardCharsets.UTF_8));
        }finally{channel.disconnect();}
    }
    static class BoundedOutput extends ByteArrayOutputStream {
        @Override public synchronized void write(byte[] bytes,int off,int len){if(count+len>16384)throw new IllegalStateException("REMOTE_OUTPUT_LIMIT");super.write(bytes,off,len);}
        @Override public synchronized void write(int value){if(count>=16384)throw new IllegalStateException("REMOTE_OUTPUT_LIMIT");super.write(value);}
    }
}
