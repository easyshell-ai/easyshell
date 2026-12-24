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

/** Inspect, install or explicitly replace an Agent over a pinned SSH connection. */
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
        return runShell(context, command, timeoutMillis, null);
    }

    public String runShell(AttemptContext context, String command, int timeoutMillis, String expectedHostKey) throws Exception {
        if (command == null || command.isBlank()) throw new IllegalArgumentException("COMMAND_REQUIRED");
        HostProvisionSettings.validate(context.settings, false);
        try (ProvisionSshConnection session = connections.apply(context)) {
            context.registerCloser(session::close);
            context.step("CONNECTING");
            session.connect(context.budget(20000));
            if (expectedHostKey != null && !expectedHostKey.equalsIgnoreCase(session.hostKeySha256())) {
                throw new IllegalStateException("MANAGED_HOST_KEY_CHANGED");
            }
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
        boolean legacy=context.legacy!=null;
        HostProvisionSettings.validate(context.settings,context.operation.equals("INSTALL")||takeover,bound||legacy);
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
            var layout = existing ? takeoverLayout(session, context) : Layout.PLAIN;
            if (layout.blocker != null) return new Result("BLOCKED_EXISTING_INSTALLATION", layout.blocker);
            if(inspect){
                if(existing)return new Result("EXISTING_INSTALLATION","READ_ONLY_INSPECTION_COMPLETE");
                if(residualPathPresent(session,context))
                    return new Result("BLOCKED_EXISTING_INSTALLATION","RESIDUAL_PATH_REQUIRES_MANUAL_CLEANUP");
                return new Result("FRESH_INSTALL_ELIGIBLE","READ_ONLY_INSPECTION_COMPLETE");
            }
            if(!takeover && existing)return new Result("BLOCKED_EXISTING_INSTALLATION","EXISTING_INSTALLATION");
            if(!arch.equals("amd64"))binary=artifacts.load(context.settings,arch);
            String installId=UUID.randomUUID().toString();
            String nonce=UUID.randomUUID().toString().replace("-","")+UUID.randomUUID().toString().replace("-","");
            String agentId=bound?context.bootstrap.agentId()
                    :legacy?context.legacy.agentId():"ag_"+UUID.randomUUID().toString().replace("-","");
            byte[] enrollmentToken=bound?context.bootstrap.enrollmentToken().getBytes(StandardCharsets.US_ASCII):null;
            byte[] bootstrapToken=legacy?context.legacy.registrationToken().getBytes(StandardCharsets.US_ASCII):null;
            byte[] config=bound?boundConfig(context,agentId,nonce)
                    :legacy?legacyConfig(context,agentId,nonce):config(context,agentId,nonce);
            byte[] unit=unit().getBytes(StandardCharsets.UTF_8);
            if (takeover && existing) takeoverExisting(session, context, layout);
            if (takeover && !existing && residualPathPresent(session, context)) {
                archiveLegacyBackupOnlyRoot(session, context);
            }
            // Repeat read-only guard immediately before the exclusive mkdir. A path that
            // is not a provable EasyShell installation is never removed here: report it
            // for manual review and leave the host untouched.
            if(existing(session,context))return new Result("BLOCKED_EXISTING_INSTALLATION","EXISTING_INSTALLATION");
            if(residualPathPresent(session,context))return new Result("BLOCKED_EXISTING_INSTALLATION","RESIDUAL_PATH_REQUIRES_MANUAL_CLEANUP");
            prepareRecord(context,installId,nonce,agentId,arch,hostKey,binary.sha256(),HostAgentArtifacts.sha(config),HostAgentArtifacts.sha(unit));
            context.beforeMutation();
            required(session,context,parents(false)+" && umask 077 && mkdir -m 700 -- "+ROOT+" && mkdir -m 700 -- "+ROOT+"/configs && mkdir -m 700 -- "+ROOT+"/state"
                    +(bound?" && mkdir -m 700 -- "+ROOT+"/identity":"")
                    +" && (set -C; printf '%s' '"+nonce+"' > "+ROOT+"/.install-marker)",10000);
            String guard=guard(nonce);
            context.step("UPLOADING");
            upload(session,context,guard,binary.bytes(),ROOT+"/.binary-new", "700");
            upload(session,context,guard,config,ROOT+"/configs/.agent-new", "600");
            if(bound)upload(session,context,guard,enrollmentToken,ROOT+"/state/enrollment-token","600");
            if(legacy)upload(session,context,guard,bootstrapToken,ROOT+"/state/bootstrap-token","600");
            String unitStage=unitStage(installId);
            required(session,context,guard+" && "+parents(false)+" && mkdir -m 700 -- "+unitStage,10000);
            upload(session,context,guard+" && "+directoryProof(unitStage,"700"),unit,unitStage+"/unit", "600");
            context.step("INSTALLING");
            required(session,context,guard+" && "+parents(false)+" && test \"$(sha256sum "+ROOT+"/.binary-new | cut -d' ' -f1)\" = '"+binary.sha256()+"' && ln -T -- "+ROOT+"/.binary-new "+ROOT+"/easyshell-agent && ln -T -- "+ROOT+"/configs/.agent-new "+ROOT+"/configs/agent.yaml && ln -T -- "+unitStage+"/unit "+UNIT,30000);
            // Remove every temporary config link before reporting installation completion.
            required(session,context,guard+fileProof(ROOT+"/configs/.agent-new",HostAgentArtifacts.sha(config),"600")
                    +fileProof(ROOT+"/.binary-new",binary.sha256(),"700")+" && unlink -- "+ROOT+"/configs/.agent-new && unlink -- "+ROOT+"/.binary-new && "+parents(false)
                    +fileProof(unitStage+"/unit",HostAgentArtifacts.sha(unit),"600")+" && unlink -- "+unitStage+"/unit && rmdir -- "+unitStage,10000);
            context.step("STARTING");
            required(session,context,guard+fileProof(ROOT+"/easyshell-agent",binary.sha256(),"700")
                    +fileProof(ROOT+"/configs/agent.yaml",HostAgentArtifacts.sha(config),"600")+fileProof(UNIT,HostAgentArtifacts.sha(unit),"600")
                    +(bound?fileProof(ROOT+"/state/enrollment-token",HostAgentArtifacts.sha(enrollmentToken),"600"):"")
                    +(legacy?fileProof(ROOT+"/state/bootstrap-token",HostAgentArtifacts.sha(bootstrapToken),"600"):"")
                    +" && "+parents(true)+" && systemctl daemon-reload"
                    +" && test \"$(systemctl show --all -p DropInPaths easyshell-agent.service)\" = DropInPaths="
                    +" && systemctl enable easyshell-agent.service && systemctl start easyshell-agent.service",30000);
            verifyService(session,context,nonce,binary.sha256());
            // The previous installation stays in its pre-takeover backup until the new
            // Agent has actually registered. Local process verification is not enough.
            context.managed(new AttemptContext.ManagedChange(installId,1,"PREPARED","INSTALLED",null,null));
            return new Result("INSTALLED_UNVERIFIED","LOCAL_SERVICE_VERIFIED_REGISTRATION_UNBOUND");
        }
    }

    private void archiveLegacyBackupOnlyRoot(ProvisionSshConnection session, AttemptContext context) throws Exception {
        if (!context.id.matches("[a-f0-9-]{36}")) throw new IllegalArgumentException("INVALID_ATTEMPT_ID");
        String backup = "/opt/easyshell.backups-" + context.id;
        String enable = "/etc/systemd/system/multi-user.target.wants/easyshell-agent.service";
        String proof = parents(true) + " && test ! -e " + UNIT + " && test ! -L " + UNIT
                + " && test ! -e " + enable + " && test ! -L " + enable + " && " + legacyBackupOnlyRootProof(ROOT)
                + " && test ! -e " + backup + " && test ! -L " + backup;
        if (command(session, context, proof, 10_000).exit() != 0) return;
        context.beforeMutation();
        required(session, context, proof + " && mv -T -- " + ROOT + " " + backup, 10_000);
    }

    private enum Layout {
        PLAIN(null), LOCAL_OVERRIDES(null), INIT("TAKEOVER_INIT_SCRIPT"),
        UNSAFE_OVERRIDES("TAKEOVER_SYSTEMD_DROP_IN"), UNVERIFIED("TAKEOVER_LAYOUT_UNVERIFIED");

        final String blocker;
        Layout(String blocker) { this.blocker = blocker; }
    }

    // Only archive the Agent's own directory. Never follow links, accept hooks, or move
    // global/vendor overrides. Output is a state code, not paths or environment values.
    static final String SERVICE_LAYOUT = """
                local_overrides() (
                    unit=/etc/systemd/system/easyshell-agent.service
                    dir=$unit.d
                    test -f "$unit" && test ! -L "$unit" && test -d "$dir" && test ! -L "$dir" || exit 1
                    case $(stat -c %u:%a:%h "$unit") in 0:600:1|0:644:1) ;; *) exit 1 ;; esac
                    case $(stat -c %u:%a "$dir") in 0:700|0:750|0:755) ;; *) exit 1 ;; esac
                    test "$(systemctl show -p FragmentPath easyshell-agent.service)" = "FragmentPath=$unit" || exit 1
                    test "$(systemctl show -p NeedDaemonReload easyshell-agent.service)" = NeedDaemonReload=no || exit 1
                    pid=$(systemctl show -p MainPID easyshell-agent.service) || exit 1
                    pid=${pid#MainPID=}
                    case "$pid" in
                        0) ;;
                        ''|*[!0-9]*) exit 1 ;;
                        *) test "$pid" -gt 1 && test "$(readlink "/proc/$pid/exe")" = /opt/easyshell/easyshell-agent || exit 1 ;;
                    esac
                    for f in "$dir"/* "$dir"/.[!.]* "$dir"/..?*; do
                        if test ! -e "$f" && test ! -L "$f"; then continue; fi
                        case ${f##*/} in .*|*[!A-Za-z0-9_.-]*) exit 1 ;; *.conf) ;; *) exit 1 ;; esac
                        test -f "$f" && test ! -L "$f" || exit 1
                        case $(stat -c %u:%a:%h "$f") in 0:600:1|0:640:1|0:644:1) ;; *) exit 1 ;; esac
                        LC_ALL=C awk '
                            /^[[:space:]]*($|[#;])/ { next }
                            /^[[:space:]]*\\[(Unit|Service)\\][[:space:]]*$/ { next }
                            /^[[:space:]]*(After|Before|Wants|Requires|Environment|EnvironmentFile|Restart|RestartSec)[[:space:]]*=/ { next }
                            { exit 1 }
                        ' "$f" || exit 1
                    done
                    set -f
                    for path in ${paths#DropInPaths=}; do
                        test "${path%/*}" = "$dir" && test -f "$path" || exit 1
                    done
                )
                if test -e /etc/init.d/easyshell-agent || test -L /etc/init.d/easyshell-agent; then
                    printf init
                else
                    paths=$(systemctl show --all -p DropInPaths easyshell-agent.service) || exit 1
                    case "$paths" in DropInPaths=*) ;; *) exit 1 ;; esac
                    if test -e /etc/systemd/system/easyshell-agent.service.d || test -L /etc/systemd/system/easyshell-agent.service.d; then
                        if local_overrides; then printf local; else printf dropin; fi
                    elif test "$paths" = DropInPaths=; then printf clear
                    else printf dropin; fi
                fi
                """;

    // Repeat this read-only check on each attempt. An earlier inspection never authorizes a takeover.
    private Layout takeoverLayout(ProvisionSshConnection session, AttemptContext c) throws Exception {
        var layout = command(session, c, SERVICE_LAYOUT, 10000);
        if (layout.exit() != 0) throw new ProvisionFailure("UNIT_INSPECTION_FAILED");
        Layout detected = switch (layout.output().trim()) {
            case "init" -> Layout.INIT;
            case "dropin" -> Layout.UNSAFE_OVERRIDES;
            case "local" -> Layout.LOCAL_OVERRIDES;
            case "clear" -> Layout.PLAIN;
            default -> throw new ProvisionFailure("UNIT_INSPECTION_FAILED");
        };
        if (detected.blocker != null) return detected;
        // A failed or legacy uninstall can leave /opt/easyshell residuals. Takeover must
        // accept a residual directory without the binary/config; otherwise a stale host can
        // never be re-added. If the binary/config exist, validate their shape.
        String rootProof="if test -e "+ROOT+" || test -L "+ROOT+"; then test -d "+ROOT+" && test ! -L "+ROOT
                +" && test \"$(stat -c %u:%a "+ROOT+")\" = 0:700"
                +" && { test ! -e "+ROOT+"/easyshell-agent || { test -f "+ROOT+"/easyshell-agent"
                +" && test ! -L "+ROOT+"/easyshell-agent"
                +" && test \"$(stat -c %u:%a "+ROOT+"/easyshell-agent)\" = 0:700; }; }"
                +" && { test ! -e "+ROOT+"/configs/agent.yaml || { test -f "+ROOT+"/configs/agent.yaml"
                +" && test ! -L "+ROOT+"/configs/agent.yaml; }; }; fi";
        String unitProof="if test -e "+UNIT+" || test -L "+UNIT+"; then test -f "+UNIT+" && test ! -L "+UNIT
                +" && test \"$(stat -c %u "+UNIT+")\" = 0"
                +" && grep -Fxq 'WorkingDirectory=/opt/easyshell' "+UNIT
                +" && grep -Fxq 'ExecStart=/opt/easyshell/easyshell-agent --config /opt/easyshell/configs/agent.yaml' "+UNIT+"; fi";
        var shape=command(session,c,parents(true)+" && "+rootProof+" && "+unitProof,10000);
        return shape.exit() == 0 ? detected : Layout.UNVERIFIED;
    }

    static String archiveOverrides(String attemptId) {
        if (!attemptId.matches("[a-f0-9-]{36}")) throw new IllegalArgumentException("INVALID_ATTEMPT_ID");
        String dir = UNIT + ".d";
        String backup = dir + ".pre-takeover-" + attemptId;
        return "test \"$(" + SERVICE_LAYOUT + ")\" = local"
                + " && test ! -e " + backup + " && test ! -L " + backup
                + " && mv -Tn -- " + dir + " " + backup
                + " && test ! -e " + dir + " && test ! -L " + dir;
    }

    /** Move the verified installation aside only after explicit operator confirmation. */
    private void takeoverExisting(ProvisionSshConnection session,AttemptContext c, Layout layout)throws Exception {
        String id=c.id;
        if(id==null||!id.matches("[a-f0-9-]{36}"))throw new IllegalArgumentException("INVALID_ATTEMPT_ID");
        String backupRoot="/opt/easyshell.pre-takeover-"+id;
        String backupUnit=UNIT+".pre-takeover-"+id;
        String backupOverrides=UNIT+".d.pre-takeover-"+id;
        String enable="/etc/systemd/system/multi-user.target.wants/easyshell-agent.service";
        // Record only an Agent identity proven to point at this exact platform origin.
        // Retirement happens after the replacement registers, never before it succeeds.
        String oldAgentId=provenOldAgentId(session,c);
        if(oldAgentId!=null)jdbc.update("UPDATE host_provision_attempt SET takeover_old_agent_id=? WHERE id=?",oldAgentId,c.id);
        required(session,c,"test ! -e "+backupRoot+" && test ! -L "+backupRoot
                +" && test ! -e "+backupUnit+" && test ! -L "+backupUnit
                +" && test ! -e "+backupOverrides+" && test ! -L "+backupOverrides
                +" && if test -L "+enable+"; then test \"$(readlink "+enable+")\" = "+UNIT+"; else test ! -e "+enable+"; fi",10000);
        boolean local = layout == Layout.LOCAL_OVERRIDES;
        c.beforeMutation();
        String stop = local ? "systemctl stop easyshell-agent.service"
                : "if systemctl list-unit-files --no-legend --no-pager easyshell-agent.service | grep -q .; then systemctl stop easyshell-agent.service; fi";
        required(session,c,"test \"$(" + SERVICE_LAYOUT + ")\" = " + (local ? "local" : "clear")
                +" && "+stop
                +" && pid="+sdValue("MainPID")+" && { test -z \"$pid\" || test \"$pid\" = 0; }"
                +" && "+noOwnedProcess(),30000);
        if (local) required(session, c, parents(true) + " && " + archiveOverrides(id), 10000);
        required(session,c,"systemctl disable easyshell-agent.service >/dev/null 2>&1 || true",10000);
        required(session,c,"if test -L "+enable+"; then test \"$(readlink "+enable+")\" = "+UNIT+" && unlink -- "+enable
                +"; elif test -e "+enable+"; then exit 1; fi"
                +" && if test -e "+ROOT+" || test -L "+ROOT+"; then mv -T -- "+ROOT+" "+backupRoot+"; fi"
                +" && if test -e "+UNIT+" || test -L "+UNIT+"; then mv -T -- "+UNIT+" "+backupUnit+"; fi"
                +" && systemctl daemon-reload",30000);
        if(existing(session,c))throw new ProvisionFailure("TAKEOVER_INCOMPLETE");
    }

    /** Reads the old Agent id only when its config points at this platform origin. */
    private String provenOldAgentId(ProvisionSshConnection session,AttemptContext c)throws Exception {
        String config=ROOT+"/configs/agent.yaml";
        var reply=command(session,c,"if test -f "+config+"; then "
                +"url=$(sed -n 's/^  url: \"\\(.*\\)\"$/\\1/p' "+config+" | head -n1); "
                +"id=$(sed -n 's/^  id: \"\\(.*\\)\"$/\\1/p' "+config+" | head -n1); "
                +"printf '%s\\n%s\\n' \"$url\" \"$id\"; fi",10000);
        if(reply.exit()!=0)return null;
        String[] lines=reply.output().trim().split("\\R",-1);
        if(lines.length<2)return null;
        if(!c.settings.url.equals(lines[0].trim()))return null;
        String id=lines[1].trim();
        return id.matches("[A-Za-z0-9_-]{1,64}")?id:null;
    }

    private Result managed(ProvisionSshConnection session,AttemptContext c,String key,HostAgentArtifacts.Binary binary)throws Exception {
        var rows=jdbc.queryForList("SELECT i.*,a.artifact_sha256,a.reconnect_generation,"
                + "CASE WHEN EXISTS (SELECT 1 FROM agent_bound_key k WHERE k.agent_id=i.agent_id) THEN 'bound' ELSE 'legacy' END AS agent_mode "
                + "FROM host_managed_install i JOIN host_provision_attempt a ON a.managed_install_id=i.id "
                + "WHERE a.id=? AND i.credential_id=? AND i.lifecycle='INSTALLED'",c.id,c.credentialId);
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
        boolean uninstall = "UNINSTALL".equals(c.operation);
        String configPath = ROOT + "/configs/agent.yaml";
        String recordedConfigSha = (String) install.get("config_sha256");
        String installationProof = guard(nonce) + " && " + parents(true) + " && " + directoryProof(ROOT+"/configs","700")
                + fileProof(ROOT+"/easyshell-agent",oldSha,"700")
                +unitProof(UNIT,(String)install.get("unit_sha256"))
                +" && test \""+sdValue("FragmentPath")+"\" = "+UNIT
                +" && test -z \""+sdValue("DropInPaths")+"\"";
        if (command(session,c,installationProof,10000).exit()!=0) {
            throw new ProvisionFailure("MANAGED_INSTALL_PROOF_FAILED");
        }
        String configSha = recordedConfigSha;
        if (command(session,c,installationProof + fileProof(configPath, configSha, "600"),10000).exit()!=0) {
            // Prove the independent installation files and private path before inspecting local edits.
            var digest = command(session, c, installationProof + privateConfigProof(configPath)
                    + " && sha256sum -- " + configPath + " | cut -d ' ' -f1", 10000);
            configSha = digest.output().trim();
            if (digest.exit() != 0 || !configSha.matches("[a-f0-9]{64}")) {
                throw new ProvisionFailure("MANAGED_AGENT_CONFIG_CHANGED");
            }
        }
        boolean preserveConfig = !recordedConfigSha.equals(configSha);
        String configProof = fileProof(configPath, configSha, "600")
                + (uninstall || preserveConfig ? privateConfigProof(configPath) : "");
        String proof = installationProof + configProof;
        String savedConfigDir = "/opt/easyshell.uninstalled-config-" + c.id;
        if (uninstall) {
            if (!c.id.matches("[a-f0-9-]{36}")) throw new IllegalStateException("INVALID_ATTEMPT_ID");
            required(session, c, proof + " && test ! -e " + savedConfigDir + " && test ! -L " + savedConfigDir, 10000);
        }
        boolean active = !uninstall && activeOrProvenStopped(session,c,nonce,oldSha);
        if (uninstall) c.step("UNINSTALLING");
        // Persistent remote claim is intentionally not reclaimed after uncertainty.
        c.beforeMutation();
        required(session,c,proof+" && mkdir -m 700 -- "+ROOT+"/.operation-lock",10000);
        long revision=((Number)install.get("revision")).longValue();
        c.managed(new AttemptContext.ManagedChange((String)install.get("id"),revision,"INSTALLED","OPERATING",null,null));
        String owned=proof+" && test -d "+ROOT+"/.operation-lock && test ! -L "+ROOT+"/.operation-lock";
        if(c.operation.equals("REINSTALL")){
            String staged=ROOT+"/.replacement-"+c.id;
            upload(session,c,owned,binary.bytes(),staged,"700");
            if (preserveConfig) {
                String agentId = String.valueOf(install.get("agent_id"));
                String mode = String.valueOf(install.get("agent_mode"));
                if (!agentId.matches("[A-Za-z0-9_.:-]{1,64}") || !(install.get("reconnect_generation") instanceof Number gen))
                    throw new ProvisionFailure("MANAGED_AGENT_CONFIG_CHANGED");
                required(session, c, owned + " && test \"$(sha256sum -- " + staged + " | cut -d' ' -f1)\" = '"
                        + binary.sha256() + "' && " + staged + " -config " + configPath
                        + " -stage-lifecycle VALIDATE_REINSTALL -lifecycle-agent-id '" + agentId + "' -lifecycle-from-mode " + mode
                        + " -migration-mode " + mode + " -lifecycle-generation " + gen.longValue()
                        + " -migration-stage " + ROOT + "/.operation-lock", 10000);
            }
            required(session, c, owned + stageReinstallBackup(ROOT, c.id), 10000);
            if(active)stopExact(session,c,owned);else proveStopped(session,c,owned);
            // Replacement is explicitly confirmed; fresh publication remains no-clobber.
            c.step("INSTALLING");
            String challenge = ROOT + "/configs/.lifecycle-reconnect-" + c.id;
            upload(session, c, owned, AttemptContext.reconnectProof(c.claim).getBytes(java.nio.charset.StandardCharsets.US_ASCII), challenge, "600");
            required(session,c,owned+" && test \"$(sha256sum "+staged+" | cut -d' ' -f1)\" = '"+binary.sha256()
                    + "' && mv -T -- "+staged+" "+ROOT+"/easyshell-agent && mv -fT -- " + challenge + " "
                    + ROOT + "/configs/.lifecycle-reconnect && systemctl start easyshell-agent.service",30000);
            verifyService(session,c,nonce,binary.sha256());
            required(session,c,guard(nonce)+configProof+" && rmdir -- "+ROOT+"/.operation-lock",10000);
            c.managed(new AttemptContext.ManagedChange((String)install.get("id"),revision+1,"OPERATING","INSTALLED",
                    binary.sha256(),null,configSha));
            return new Result("INSTALLED_UNVERIFIED","REINSTALL_LOCALLY_VERIFIED");
        }
        stopManagedForUninstall(session, c, owned, oldSha);
        String enable="/etc/systemd/system/multi-user.target.wants/easyshell-agent.service";
        required(session,c,owned+" && "+parents(true)+" && if test -L "+enable+"; then test \"$(readlink "+enable+")\" = "+UNIT+" && unlink -- "+enable+"; elif test -e "+enable+"; then exit 1; fi",10000);
        // The last observed hash is not a deletion baseline. Reinstall and other lifecycle
        // operations can make edited YAML match it, so preserve every proven private config.
        required(session, c, owned + archivePrivateConfig(configPath, savedConfigDir), 10000);
        // Compatibility with interrupted/earlier staging: never leave another owned secret link.
        optionalUnlink(session,c,nonce,ROOT+"/configs/.agent-new",recordedConfigSha,"600");
        optionalOwnedUnlink(session, c, nonce, ROOT + "/configs/.lifecycle-reconnect");
        // Each file is individually revalidated. No recursive removal and no symlink following.
        for(var entry:List.of(new String[]{ROOT+"/easyshell-agent",oldSha,"700"},new String[]{UNIT,(String)install.get("unit_sha256"),"unit"})){
            String proven="unit".equals(entry[2])?unitProof(entry[0],entry[1]):fileProof(entry[0],entry[1],entry[2]);
            required(session,c,guard(nonce)+" && "+parents(true)+proven+" && unlink -- "+entry[0],10000);
        }
        required(session,c,guard(nonce)+" && systemctl daemon-reload",10000);
        // Token and bound-private-key state must not survive a managed uninstall. Only
        // known, root-owned regular files are unlinked; unknown files are preserved.
        for (String file : List.of(ROOT + "/state/enrollment-token", ROOT + "/state/agent-token",
                ROOT + "/state/bootstrap-token", ROOT + "/identity/identity.json",
                ROOT + "/identity/ownership.json", ROOT + "/identity/enrolled")) {
            optionalOwnedUnlink(session, c, nonce, file);
        }
        // Backups are EasyShell-owned but must survive uninstall for recovery. Move them
        // outside the managed root instead of deleting them, so a clean re-add is possible.
        required(session,c,guard(nonce)+archiveReinstallBackups(ROOT, savedConfigDir),10000);
        // Empty directories are removed with rmdir, which is a no-op when a directory
        // contains anything we did not create. No recursive deletion is used.
        for (String directory : List.of(ROOT + "/configs", ROOT + "/state", ROOT + "/identity")) {
            required(session, c, guard(nonce) + " && if test -d " + directory + " && test ! -L " + directory
                    + "; then rmdir -- " + directory + " || true; fi", 10000);
        }
        required(session, c, guard(nonce) + " && unlink -- " + ROOT + "/.install-marker"
                + " && rmdir -- " + ROOT + "/.operation-lock", 10000);
        required(session, c, "if test -d " + ROOT + " && test ! -L " + ROOT
                + "; then rmdir -- " + ROOT + " || true; fi", 10000);
        c.managed(new AttemptContext.ManagedChange((String)install.get("id"),revision+1,"OPERATING","UNINSTALLED_RESIDUALS",null,null));
        c.step("VERIFYING");
        var residual = command(session, c, "if test -e " + ROOT + " || test -L " + ROOT
                + "; then printf residual; else printf clean; fi", 10000);
        if (residual.exit() != 0 || !Set.of("residual", "clean").contains(residual.output().trim())) {
            throw new IllegalStateException("UNINSTALL_VERIFICATION_FAILED");
        }
        return new Result("UNINSTALLED", residual.output().trim().equals("clean")
                ? "UNINSTALLED_WITH_CONFIG_BACKUP" : "UNINSTALLED_WITH_RETAINED_RESIDUALS");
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

    private static String privateConfigProof(String path) {
        return " && test -f " + path + " && test ! -L " + path
                + " && test \"$(stat -c %u:%a:%h " + path + ")\" = 0:600:1";
    }

    static String archivePrivateConfig(String configPath, String backupDirectory) {
        return privateConfigProof(configPath) + " && mkdir -m 700 -- " + backupDirectory
                + " && mv -T -- " + configPath + " " + backupDirectory + "/agent.yaml";
    }

    static String stageReinstallBackup(String root, String attemptId) {
        if (!attemptId.matches("[a-f0-9-]{36}")) throw new IllegalArgumentException("INVALID_ATTEMPT_ID");
        String backups = root + "/backups";
        String destination = backups + "/reinstall-" + attemptId;
        return " && { test -e " + backups + " || mkdir -m 700 -- " + backups + "; } && "
                + directoryProof(backups, "700") + " && mkdir -m 700 -- " + destination
                + " && ln -T -- " + root + "/easyshell-agent " + destination + "/easyshell-agent";
    }

    static String archiveReinstallBackups(String root, String archive) {
        String backups = root + "/backups";
        String legacy = archive + "/legacy-reinstall";
        return " && " + directoryProof(archive, "700")
                + " && { if test -e " + backups + " || test -L " + backups + "; then "
                + directoryProof(backups, "700") + " && test ! -e " + archive + "/backups && test ! -L " + archive + "/backups"
                + " && mv -T -- " + backups + " " + archive + "/backups; fi; }"
                + " && for file in " + root + "/.backup-*; do "
                + "if ! test -e \"$file\" && ! test -L \"$file\"; then continue; fi; "
                + "name=${file##*/}; if ! " + legacyBackupFileProof() + "; then continue; fi; "
                + "{ test -d " + legacy + " || mkdir -m 700 -- " + legacy + "; } && "
                + directoryProof(legacy, "700") + " && test ! -e " + legacy + "/\"$name\" && test ! -L " + legacy + "/\"$name\""
                + " && mv -T -- \"$file\" " + legacy + "/\"$name\" || exit 1; done";
    }

    static String legacyBackupOnlyRootProof(String root) {
        // Include hidden entries so unknown files, symlinks and operation locks cannot be moved.
        return directoryProof(root, "700") + " && ( seen=0; for file in " + root + "/* " + root + "/.[!.]* " + root + "/..?*; do "
                + "if ! test -e \"$file\" && ! test -L \"$file\"; then continue; fi; "
                + "name=${file##*/}; " + legacyBackupFileProof() + " || exit 1; seen=1; done; test \"$seen\" = 1 )";
    }

    private static String legacyBackupFileProof() {
        return "{ test \"${#name}\" = 44 && printf '%s\\n' \"$name\" | grep -Eq '^\\.backup-[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$'"
                + " && test -f \"$file\" && test ! -L \"$file\" && test \"$(stat -c %u:%a:%h -- \"$file\")\" = 0:700:1; }";
    }
    private String unitProof(String path,String hash){
        if(!hash.matches("[a-f0-9]{64}"))throw new IllegalStateException("INVALID_MANAGED_DIGEST");
        return " && test -f "+path+" && test ! -L "+path
                +" && { test \"$(stat -c %u:%a "+path+")\" = 0:600 || test \"$(stat -c %u:%a "+path+")\" = 0:644; }"
                +" && test \"$(sha256sum "+path+" | cut -d' ' -f1)\" = '"+hash+"'";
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
    private void optionalOwnedUnlink(ProvisionSshConnection s,AttemptContext c,String nonce,String path)throws Exception{
        String parent=path.substring(0,path.lastIndexOf('/'));
        required(s,c,guard(nonce)+" && if test -e "+path+" || test -L "+path+"; then "
                +"test -d "+parent+" && test ! -L "+parent
                +" && test \"$(stat -c %u:%a "+parent+")\" = 0:700"
                +" && test -f "+path+" && test ! -L "+path
                +" && test \"$(stat -c %u:%a "+path+")\" = 0:600 && unlink -- "+path+"; fi",10000);
    }

    private void optionalUnlink(ProvisionSshConnection s,AttemptContext c,String nonce,String path,String digest,String mode)throws Exception{
        required(s,c,guard(nonce)+" && "+parents(true)+" && if test -e "+path+" || test -L "+path+"; then true"+fileProof(path,digest,mode)+" && unlink -- "+path+"; fi",10000);
    }
    private boolean activeOrProvenStopped(ProvisionSshConnection s,AttemptContext c,String nonce,String sha)throws Exception {
        String state=required(s,c,sdShow("ActiveState"),10000).trim();
        if(state.equals("active")){verifyServiceEvidence(s,c,nonce,sha);return true;}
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

    private void stopManagedForUninstall(ProvisionSshConnection session, AttemptContext context, String proof, String binarySha) throws Exception {
        // A crash-looping unit can be between restarts with MainPID=0. Stop the proven unit
        // to cancel the restart; where a process exists, prove its executable first.
        required(session, context, proof + " && pid=" + sdValue("MainPID")
                + " && case \"$pid\" in ''|*[!0-9]*) exit 1 ;; esac"
                + " && { test \"$pid\" = 0 || { test \"$pid\" -gt 1"
                + " && test \"$(readlink /proc/$pid/exe)\" = " + ROOT + "/easyshell-agent"
                + " && test \"$(sha256sum /proc/$pid/exe | cut -d ' ' -f1)\" = '" + binarySha + "'; }; }"
                + " && systemctl stop easyshell-agent.service", 30000);
        proveStopped(session, context, proof);
    }

    private boolean existing(ProvisionSshConnection session,AttemptContext c)throws Exception {
        // Inspection is about an actual EasyShell installation, not the mere presence of
        // /opt/easyshell. Backups/staging directories are residuals and must not turn a
        // clean add into EXISTING_INSTALLATION.
        var units=command(session,c,"systemctl list-unit-files --no-legend --no-pager easyshell-agent.service",10000);
        if(units.exit()!=0){
            // Ubuntu/systemd returns 1 for no matching files. Accept only that exact empty
            // result corroborated by a successful, explicit not-found LoadState query.
            if(units.exit()!=1 || !units.output().isBlank())throw new ProvisionFailure("UNIT_INSPECTION_FAILED");
            var load=command(session,c,sdShow("LoadState"),10000);
            if(load.exit()!=0 || !load.output().trim().equals("not-found"))throw new ProvisionFailure("UNIT_ABSENCE_NOT_PROVEN");
        }
        var signals=command(session,c,"if test -e "+ROOT+"/easyshell-agent || test -L "+ROOT+"/easyshell-agent"
                +" || test -e "+ROOT+"/configs/agent.yaml || test -L "+ROOT+"/configs/agent.yaml"
                +" || test -e /etc/init.d/easyshell-agent || test -L /etc/init.d/easyshell-agent"
                +" || test -e /etc/systemd/system/easyshell-agent.service.d || test -L /etc/systemd/system/easyshell-agent.service.d"
                +"; then printf existing; else printf absent; fi",10000);
        if(signals.exit()!=0)throw new IllegalStateException("INSPECTION_FAILED");
        if(!Set.of("existing","absent").contains(signals.output()))throw new IllegalStateException("INSPECTION_FAILED");
        var processes=command(session,c,"pgrep -x easyshell-agent >/dev/null",10000);
        if(processes.exit()!=0&&processes.exit()!=1)throw new IllegalStateException("INSPECTION_FAILED");
        return !units.output().isBlank()||signals.output().equals("existing")||processes.exit()==0;
    }

    /** Any path that would collide with a fresh install but is not a proven install. */
    private boolean residualPathPresent(ProvisionSshConnection session,AttemptContext c)throws Exception {
        String enable="/etc/systemd/system/multi-user.target.wants/easyshell-agent.service";
        var result=command(session,c,"if test -e "+ROOT+" || test -L "+ROOT+" || test -e "+enable+" || test -L "+enable
                +"; then printf residual; else printf clean; fi",10000);
        if(result.exit()!=0)throw new IllegalStateException("INSPECTION_FAILED");
        if(!Set.of("residual","clean").contains(result.output()))throw new IllegalStateException("INSPECTION_FAILED");
        return result.output().equals("residual");
    }

    private void prepareRecord(AttemptContext c,String id,String nonce,String agent,String arch,String key,String binary,String config,String unit)throws Exception {
        c.step("CHECKING_TARGET");
        String inventory=json.writeValueAsString(List.of(ROOT+"/.install-marker",ROOT+"/.binary-new",ROOT+"/configs/.agent-new",unitStage(id)+"/unit",ROOT+"/easyshell-agent",ROOT+"/configs/agent.yaml",UNIT));
        var prepared=new HashMap<String,Object>();
        prepared.put("nonce",nonce);prepared.put("agent",agent);prepared.put("arch",arch);prepared.put("key",key);
        prepared.put("binary",binary);prepared.put("config",config);prepared.put("unit",unit);prepared.put("unitPath",UNIT);prepared.put("inventory",inventory);
        c.managed(new AttemptContext.ManagedChange(id,0,null,"PREPARED",null,Map.copyOf(prepared)));
    }

    public static String guard(String nonce){
        if(!nonce.matches("[a-f0-9]{64}"))throw new IllegalArgumentException("Invalid install nonce");
        return "test -d "+ROOT+" && test ! -L "+ROOT+" && test \"$(stat -c %u:%a "+ROOT+")\" = 0:700 && test -f "+ROOT+"/.install-marker && test ! -L "+ROOT+"/.install-marker && test \"$(stat -c %u:%a "+ROOT+"/.install-marker)\" = 0:600 && test \"$(cat "+ROOT+"/.install-marker)\" = '"+nonce+"'";
    }

    private void upload(ProvisionSshConnection session,AttemptContext c,String guard,byte[] bytes,String destination,String mode)throws Exception {
        required(session,c,guard+" && umask 077 && (set -C; : > "+destination+") && chmod "+mode+" -- "+destination,10000);
        c.step("UPLOADING");
        session.upload(bytes,destination,c.budget(90000),c);
        required(session,c,guard+" && test ! -L "+destination+" && test \"$(stat -c %a "+destination+")\" = "+mode+" && test \"$(sha256sum "+destination+" | cut -d' ' -f1)\" = '"+HostAgentArtifacts.sha(bytes)+"'",10000);
    }

    private static final String AGENT_DEFAULTS = "\n  file:\n    enabled: true\n    root: /\n    allow-system-root: true\n    readonly: false"
            + "\nheartbeat:\n  interval: 30\nlog:\n  level: info\n";

    private byte[] legacyConfig(AttemptContext c,String agent,String installationProof)throws Exception {
        // The one-time bootstrap token is uploaded separately as /state/bootstrap-token.
        // No platform-wide registration secret is written for a new managed install.
        return ("server:\n  url: "+json.writeValueAsString(c.settings.url)
                +"\nagent:\n  id: "+json.writeValueAsString(agent)
                +"\n  installation-proof: "+json.writeValueAsString(installationProof)
                +"\n  token-file: "+json.writeValueAsString(ROOT+"/state/agent-token")
                +"\n  bootstrap-token-file: "+json.writeValueAsString(ROOT+"/state/bootstrap-token")
                + AGENT_DEFAULTS).getBytes(StandardCharsets.UTF_8);
    }

    private byte[] config(AttemptContext c,String agent,String installationProof)throws Exception {
        // JSON string scalars are valid YAML scalars. Secret bytes travel only through SFTP.
        return ("server:\n  url: "+json.writeValueAsString(c.settings.url)+"\n  registration-secret: "+json.writeValueAsString(c.settings.bootstrap)
                +"\nagent:\n  id: "+json.writeValueAsString(agent)+"\n  installation-proof: "+json.writeValueAsString(installationProof)
                + AGENT_DEFAULTS).getBytes(StandardCharsets.UTF_8);
    }

    private byte[] boundConfig(AttemptContext c,String agent,String installationProof)throws Exception {
        AttemptContext.BoundBootstrap bound=c.bootstrap;
        if(bound==null || bound.enrollmentToken()==null)throw new IllegalStateException("BOUND_ENROLLMENT_REQUIRED");
        // No shared registration secret is written. The private enrollment file is uploaded
        // separately with mode 0600 and is removed by the Agent after a successful bind.
        return ("server:\n  url: "+json.writeValueAsString(bound.serverUrl())
                +"\nagent:\n  id: "+json.writeValueAsString(agent)
                +"\n  installation-proof: "+json.writeValueAsString(installationProof)
                +"\n  auth-mode: bound\n  identity-dir: "+json.writeValueAsString(ROOT+"/identity")
                +"\n  identity-server-url: "+json.writeValueAsString(bound.serverUrl())
                +"\n  generation: "+bound.generation()
                +"\n  enrollment-token-file: "+json.writeValueAsString(ROOT+"/state/enrollment-token")
                +"\n  allow-insecure-http: "+(bound.allowInsecureHttp()?"true":"false")
                + AGENT_DEFAULTS).getBytes(StandardCharsets.UTF_8);
    }
    static String unit(){return "[Unit]\nDescription=EasyShell Agent\nAfter=network.target\n[Service]\nType=simple\nExecStart=/opt/easyshell/easyshell-agent --config /opt/easyshell/configs/agent.yaml\nWorkingDirectory=/opt/easyshell\nRestart=on-failure\nRestartSec=10\n[Install]\nWantedBy=multi-user.target\n";}

    private void verifyService(ProvisionSshConnection session,AttemptContext c,String nonce,String sha)throws Exception {
        c.step("VERIFYING");
        verifyServiceEvidence(session,c,nonce,sha);
    }

    private void verifyServiceEvidence(ProvisionSshConnection session,AttemptContext c,String nonce,String sha)throws Exception {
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
            session.setConfig("PreferredAuthentications",context.authType.equals("key")?"publickey":"password,keyboard-interactive");
            session.setTimeout(10000);
            return new ProvisionSshConnection(){
                private String acceptedSha256;
                public void connect(int timeout)throws JSchException{
                    acceptedSha256=connectAndPin(session,timeout,context,pinned);
                }
                public String hostKeySha256(){return acceptedSha256;}
                public Reply command(String command,int timeout,AttemptContext c)throws Exception{return channelCommand(session,c,command,timeout);}
                public void upload(byte[] bytes,String destination,int timeout,AttemptContext c)throws Exception{
                    ChannelSftp channel=(ChannelSftp)session.openChannel("sftp");
                    long until=System.nanoTime()+java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeout);
                    try{
                        channel.connect(Math.min(timeout,20000));
                        channel.put(new ByteArrayInputStream(bytes),destination,new SftpProgressMonitor(){
                            public void init(int op,String src,String dest,long max){}
                            public boolean count(long count){if(System.nanoTime()>=until)return false;try{c.checkpoint();return true;}catch(Exception failed){return false;}}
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

    String connectAndPin(Session session, int timeout, AttemptContext context, PinnedHostKeyRepository pinned)
            throws JSchException {
        session.setHostKeyRepository(pinned);
        session.setConfig("StrictHostKeyChecking", "yes");
        try {
            session.connect(timeout);
        } catch (JSchChangedHostKeyException changed) {
            throw new ProvisionFailure("SSH_HOST_KEY_CHANGED");
        } catch (JSchUnknownHostKeyException | JSchRevokedHostKeyException untrusted) {
            throw new ProvisionFailure("SSH_HOST_KEY_UNTRUSTED");
        }
        // JSch can still reject the key or fail authentication after the repository check.
        String accepted = pinned.seenSha256();
        if (accepted == null) throw new ProvisionFailure("SSH_HOST_KEY_MISSING");
        pinHostKey(context, accepted);
        return accepted;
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
    private void pinHostKey(AttemptContext context,String seen){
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
                c.checkpoint();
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
