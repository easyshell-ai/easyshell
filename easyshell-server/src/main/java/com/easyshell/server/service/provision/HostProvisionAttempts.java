package com.easyshell.server.service.provision;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import lombok.extern.slf4j.Slf4j;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.*;

/** Provision-specific durable coordinator. Never executes the removed legacy SSH installer. */
@Slf4j
@Service
public class HostProvisionAttempts {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final LiteUserAccess users;
    private final UserRepository userRepository;
    private final AuditLogService audit;
    private final ObjectProvider<HostProvisionTransport> transports;
    private final String owner = UUID.randomUUID().toString();
    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(16), runnable -> { var t = new Thread(runnable, "host-provision"); t.setDaemon(true); return t; },
            new ThreadPoolExecutor.AbortPolicy());
    private final ConcurrentMap<String, FutureTask<Void>> running = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, AttemptContext> contexts = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, AttemptContext.ManagedChange> pendingManagedSuccess = new ConcurrentHashMap<>();
    private volatile boolean ready;
    @org.springframework.beans.factory.annotation.Autowired private HostProvisionOwner ownership;
    @org.springframework.beans.factory.annotation.Autowired private HostProvisionSettings settings;
    @org.springframework.beans.factory.annotation.Autowired private HostAgentArtifacts artifacts;
    @org.springframework.beans.factory.annotation.Autowired private com.easyshell.server.service.AgentBootstrapService bootstrap;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.easyshell.server.ai.service.ChatNotificationService notifications;

    public HostProvisionAttempts(JdbcTemplate jdbc, PlatformTransactionManager manager, LiteUserAccess users,
                                 UserRepository userRepository, AuditLogService audit, ObjectProvider<HostProvisionTransport> transports) {
        this.jdbc = jdbc; this.users = users; this.userRepository = userRepository; this.audit = audit; this.transports = transports;
        this.tx = new TransactionTemplate(manager);
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @EventListener(ApplicationReadyEvent.class)
    public synchronized void recover() {
        if (ready) return;
        try {
            settings.prepareRuntime();
            ownership.acquire();
            tx.executeWithoutResult(status -> {
                var rows = jdbc.queryForList("SELECT id,status,claim_token FROM host_provision_attempt WHERE finished_at IS NULL FOR UPDATE");
                for (var row : rows) finishInTransaction((String) row.get("id"), (String) row.get("status"),
                        (String) row.get("claim_token"), "INTERRUPTED_UNKNOWN", "PREVIOUS_PROCESS_INTERRUPTED");
                jdbc.update("UPDATE host_credential SET active_attempt_id=NULL WHERE active_attempt_id IN (SELECT id FROM host_provision_attempt WHERE finished_at IS NOT NULL)");
                int changed=jdbc.update("UPDATE host_provision_owner SET owner_id=? WHERE id=1",owner);
                if(changed==0)jdbc.update("INSERT INTO host_provision_owner(id,owner_id) VALUES(1,?)", owner);
            });
            ready = true;
        } catch (Exception ex) {
            ownership.close();
            throw new IllegalStateException("Provisioning requires exclusive single-server ownership", ex);
        }
    }

    /**
     * Explicitly forgets the per-host SSH key pin. The next connection is TOFU again.
     * Refused while an attempt is active so a reset cannot race a live handshake.
     */
    public void resetHostKey(Long credentialId) {
        var actor = users.requireActive(SecurityContextHolder.getContext().getAuthentication());
        tx.executeWithoutResult(status -> {
            var rows = jdbc.queryForList(
                    "SELECT active_attempt_id,lifecycle_session_id FROM host_credential WHERE id=? AND archived_at IS NULL FOR UPDATE",
                    credentialId);
            if (rows.isEmpty()) throw new BusinessException(404, "TARGET_NOT_FOUND");
            if (rows.get(0).get("active_attempt_id") != null || rows.get(0).get("lifecycle_session_id") != null) {
                throw new BusinessException(409, "PROVISION_ACTIVE");
            }
            jdbc.update("UPDATE host_credential SET host_key_sha256=NULL WHERE id=?", credentialId);
            jdbc.update("UPDATE host_managed_install SET host_key_sha256=NULL WHERE credential_id=?", credentialId);
            audit.logSync(actor.getId(), actor.getUsername(), "HOST_SSH_KEY_RESET",
                    "host_credential", credentialId.toString(), "FORGET_PIN", null, "success");
        });
    }

    public String queue(Long credentialId) {
        return queue(credentialId,"INSTALL");
    }

    public String queue(Long credentialId, String operation) {
        return queue(credentialId,operation,null);
    }
    private String queue(Long credentialId,String operation,String confirmationId) {
        return queue(credentialId,operation,confirmationId,tx,id -> {});
    }

    /** The tool reference and attempt commit before any transport can start. */
    public String queueLinked(Long credentialId, java.util.function.Consumer<String> persistReference) {
        if (!TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("PROVISION_REFERENCE_TRANSACTION_REQUIRED");
        var joined = new TransactionTemplate(tx.getTransactionManager());
        return queue(credentialId,"INSTALL",null,joined,persistReference);
    }

    private String queue(Long credentialId,String operation,String confirmationId,TransactionTemplate transaction,
                         java.util.function.Consumer<String> persistReference) {
        if (!Set.of("INSTALL","INSPECT","REINSTALL","UNINSTALL","TAKEOVER").contains(operation)) throw new BusinessException(400,"INVALID_OPERATION");
        if (!ready) throw BusinessException.coded(503, "PROVISION_OWNER_NOT_READY");
        Long actor = users.requireActive(SecurityContextHolder.getContext().getAuthentication()).getId();
        var frozen=settings.freeze();
        if (("INSTALL".equals(operation) || "TAKEOVER".equals(operation))
                && (frozen.url==null || frozen.url.isBlank())) {
            throw BusinessException.coded(503, "SERVER_URL_NOT_CONFIGURED");
        }
        return transaction.execute(status -> {
            // Shared row serializes normalized duplicate saves and attempt/archive changes.
            requireOwner();
            var user = userRepository.findByIdForUpdate(actor).filter(u -> Integer.valueOf(1).equals(u.getStatus()))
                    .orElseThrow(() -> new BusinessException(401, "ACTIVE_USER_REQUIRED"));
            var targets = jdbc.queryForList("SELECT active_attempt_id,archived_at,provision_status,target_revision,eligible_revision,bootstrap_session_id,lifecycle_session_id FROM host_credential WHERE id=? FOR UPDATE", credentialId);
            if (targets.isEmpty()) throw BusinessException.coded(404, "TARGET_NOT_FOUND");
            var target = targets.get(0);
            if (target.get("archived_at") != null) throw BusinessException.coded(409, "TARGET_ARCHIVED");
            if (target.get("active_attempt_id") != null) throw BusinessException.coded(409, "PROVISION_ALREADY_ACTIVE");
            if (target.get("lifecycle_session_id") != null) throw BusinessException.coded(409, "LIFECYCLE_SESSION_ACTIVE");
            String previous = (String) target.get("provision_status");
            boolean eligible=target.get("eligible_revision")!=null && ((Number)target.get("eligible_revision")).longValue()==((Number)target.get("target_revision")).longValue();
            if (operation.equals("INSTALL") && !eligible && !previous.equals("SAVED"))
                throw BusinessException.coded(409, "TARGET_RECONCILIATION_REQUIRED");
            if (operation.equals("TAKEOVER")
                    && !Set.of("EXISTING_INSTALLATION","BLOCKED_EXISTING_INSTALLATION","FAILED","INTERRUPTED_UNKNOWN").contains(previous))
                throw new BusinessException(409, "TAKEOVER_NOT_ELIGIBLE");
            Map<String,Object> confirmation=null;
            if(operation.equals("REINSTALL")||operation.equals("UNINSTALL")){
                var confirmations=jdbc.queryForList("SELECT * FROM host_provision_confirmation WHERE id=? AND actor_id=? AND credential_id=? AND consumed_at IS NULL AND expires_at>? FOR UPDATE",confirmationId,actor,credentialId,Timestamp.from(Instant.now()));
                if (confirmations.isEmpty()) throw BusinessException.coded(409, "CONFIRMATION_INVALID_OR_EXPIRED");
                confirmation=confirmations.get(0);
                var installations=jdbc.queryForList("SELECT revision,target_revision,lifecycle FROM host_managed_install WHERE id=? AND credential_id=? FOR UPDATE",confirmation.get("install_id"),credentialId);
                if(installations.isEmpty()||!operation.equals(confirmation.get("operation"))
                        ||!installations.get(0).get("revision").toString().equals(confirmation.get("install_revision").toString())
                        ||!target.get("target_revision").toString().equals(confirmation.get("target_revision").toString())
                        || !"INSTALLED".equals(installations.get(0).get("lifecycle"))) {
                    throw BusinessException.coded(409, "CONFIRMATION_TARGET_CHANGED");
                }
                jdbc.update("UPDATE host_provision_confirmation SET consumed_at=? WHERE id=? AND consumed_at IS NULL",Timestamp.from(Instant.now()),confirmationId);
            }
            String id = UUID.randomUUID().toString();
            var queuedAt = Instant.now();
            var now = Timestamp.from(queuedAt);
            jdbc.update("INSERT INTO host_provision_attempt(id,credential_id,initiated_by,actor_name,operation,target_revision,status,owner_id,summary,stage_log,created_at,updated_at,deadline_at,bootstrap_session_id) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    id, credentialId, actor, user.getUsername(), operation, target.get("target_revision"), "QUEUED", owner, "QUEUED", queuedAt+" QUEUED", now, now, Timestamp.from(queuedAt.plusSeconds(300)), target.get("bootstrap_session_id"));
            jdbc.update("UPDATE host_credential SET active_attempt_id=?,latest_attempt_id=?,provision_status='QUEUED' WHERE id=?", id, id, credentialId);
            if (confirmation != null) {
                Long generation = null;
                if ("REINSTALL".equals(operation) || "UNINSTALL".equals(operation)) {
                    var active = jdbc.queryForList("SELECT h.generation FROM host_managed_install i JOIN host_identity h "
                            + "ON h.agent_id=i.agent_id WHERE i.id=? AND h.active=1", Long.class, confirmation.get("install_id"));
                    if (active.size() != 1 || active.get(0) <= 0) {
                        throw BusinessException.coded(409, "AGENT_IDENTITY_NOT_ACTIVE");
                    }
                    generation = active.get(0);
                }
                jdbc.update("UPDATE host_provision_attempt SET managed_install_id=?,artifact_sha256=?,reconnect_generation=? WHERE id=?",
                        confirmation.get("install_id"), confirmation.get("artifact_sha256"), generation, id);
            }
            if ("UNINSTALL".equals(operation)) {
                jdbc.update("UPDATE agent SET lifecycle_state='DELETING' WHERE id="
                        + "(SELECT agent_id FROM host_managed_install WHERE id=?)", confirmation.get("install_id"));
            }
            audit.logSync(actor, user.getUsername(), "HOST_PROVISION_QUEUED", "host_provision_attempt", id, "QUEUED", null, "success");
            persistReference.accept(id);
            if (notifications != null && !"INSPECT".equals(operation)) {
                String address = jdbc.queryForObject("SELECT ip FROM host_credential WHERE id=?", String.class, credentialId);
                notifyOperation(actor, credentialId, id, operation, address, "QUEUED");
            }
            reserveWorker(id, credentialId, frozen);
            return id;
        });
    }

    /** Batch admission must not report targets as accepted when the worker queue is full. */
    public boolean hasWorkerCapacity() {
        return !executor.isShutdown() && (executor.getActiveCount() < executor.getMaximumPoolSize()
                || executor.getQueue().remainingCapacity() > 0);
    }

    public void lockForSave() { requireOwner(); }
    private void requireOwner() {
        if (!ownership.valid()) {
            ready = false;
            contexts.values().forEach(AttemptContext::cancel);
            throw BusinessException.coded(503, "PROVISION_OWNER_LOST");
        }
        var current = jdbc.queryForList("SELECT owner_id FROM host_provision_owner WHERE id=1 FOR UPDATE");
        if (!ready || current.isEmpty() || !owner.equals(current.get(0).get("owner_id")))
            throw BusinessException.coded(503, "PROVISION_OWNER_NOT_READY");
    }

    private void reserveWorker(String id, Long credential, HostProvisionSettings.Snapshot frozen) {
        // Reserve capacity in the actual bounded executor while admission can still record
        // a rejection. The worker cannot touch the database or transport until commit.
        var committed = new CountDownLatch(1);
        var task = new FutureTask<Void>(() -> {
            try {
                committed.await();
            } catch (InterruptedException cancelled) {
                running.remove(id);
                Thread.currentThread().interrupt();
                return null;
            }
            execute(id, credential, frozen);
            return null;
        });
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCompletion(int status) {
                if (status == STATUS_COMMITTED) {
                    committed.countDown();
                } else if (running.remove(id, task)) {
                    task.cancel(true);
                    executor.remove(task);
                }
            }
        });
        running.put(id, task);
        try {
            executor.execute(task);
        } catch (RejectedExecutionException rejected) {
            running.remove(id, task);
            // The terminal audit is durable via audit_pending and the existing retry sweep.
            finishInTransaction(id, "QUEUED", null, "FAILED", "EXECUTOR_REJECTED");
        }
    }

    private void execute(String id, Long credential, HostProvisionSettings.Snapshot frozen) {
        String token = UUID.randomUUID().toString();
        AttemptContext context=null;
        try {
            int claimed = tx.execute(status -> {
                requireOwner();
                Instant now = Instant.now();
                return jdbc.update("UPDATE host_provision_attempt SET status='PREFLIGHT',claim_token=?,"
                                + "reconnect_proof_sha256=CASE WHEN operation='REINSTALL' THEN ? ELSE NULL END,"
                                + "summary='PREFLIGHT',stage_log=CONCAT(stage_log,?),updated_at=? "
                                + "WHERE id=? AND owner_id=? AND status='QUEUED' AND claim_token IS NULL AND finished_at IS NULL",
                        token, AttemptContext.digest(AttemptContext.reconnectProof(token)), "\n" + now + " PREFLIGHT",
                        Timestamp.from(now), id, owner);
            });
            if (claimed != 1) return;
            var row=jdbc.queryForMap("SELECT a.operation,a.initiated_by,a.deadline_at,a.target_revision,c.ip,c.ssh_port,c.ssh_username,c.auth_type,c.ssh_password_encrypted,c.ssh_private_key_encrypted,a.bootstrap_session_id AS attempt_bootstrap_session_id,c.bootstrap_session_id AS credential_bootstrap_session_id,s.mode AS bootstrap_mode FROM host_provision_attempt a JOIN host_credential c ON c.id=a.credential_id LEFT JOIN agent_bootstrap_session s ON s.id=COALESCE(a.bootstrap_session_id,c.bootstrap_session_id) WHERE a.id=?",id);
            AttemptContext.BoundBootstrap bound=null;
            AttemptContext.LegacyBootstrap legacy=null;
            Object frozenSession=row.get("attempt_bootstrap_session_id");
            Object sessionValue=frozenSession!=null?frozenSession:row.get("credential_bootstrap_session_id");
            if (sessionValue!=null) {
                String sessionId=sessionValue.toString();
                String mode=row.get("bootstrap_mode")==null?null:String.valueOf(row.get("bootstrap_mode"));
                if ("bound".equals(mode)) {
                    // TAKEOVER rebuilds the Agent config just like INSTALL, so it must consume
                    // the one-time bound enrollment material rather than the marker used by
                    // managed REINSTALL/UNINSTALL operations.
                    bound=Set.of("INSTALL","TAKEOVER").contains(row.get("operation"))
                            ? bootstrap.boundDeployMaterial(sessionId)
                            : bootstrap.boundDeployMarker(sessionId);
                    if (bound==null) throw new IllegalStateException("BOOTSTRAP_SESSION_NOT_BOUND");
                } else if ("legacy".equals(mode) && Set.of("INSTALL", "TAKEOVER").contains(row.get("operation"))) {
                    legacy=bootstrap.legacyDeployMaterial(sessionId);
                    if (legacy==null) throw new IllegalStateException("BOOTSTRAP_SESSION_NOT_LEGACY");
                }
            }
            context=new AttemptContext(id,token,(String)row.get("operation"),credential,((Number)row.get("initiated_by")).longValue(),
                    (String)row.get("ip"),((Number)row.get("ssh_port")).intValue(),(String)row.get("ssh_username"),(String)row.get("auth_type"),
                    (String)row.get("key".equals(row.get("auth_type"))?"ssh_private_key_encrypted":"ssh_password_encrypted"),
                     row.get("target_revision").toString(),((Timestamp)row.get("deadline_at")).toInstant(),frozen,stage->step(id,token,stage),change->managedChange(id,token,change),bound,legacy);
            contexts.put(id,context);
            var transport = transports.getIfAvailable();
            if (transport == null) {
                finish(id, "PREFLIGHT", token, "FAILED", "TRANSPORT_REVIEW_REQUIRED");
                return;
            }
            Instant deadline = jdbc.queryForObject("SELECT deadline_at FROM host_provision_attempt WHERE id=?", Timestamp.class, id).toInstant();
            if (!Instant.now().isBefore(deadline)) { finishCurrent(id,token,"FAILED","PREFLIGHT_DEADLINE"); return; }
            var result = transport.execute(context);
            if (!Instant.now().isBefore(deadline)) {
                finishCurrent(id,token,"INTERRUPTED_UNKNOWN","DEADLINE_OUTCOME_UNKNOWN");
                return;
            }
            String outcome = Set.of("INSTALLED_UNVERIFIED", "FAILED", "BLOCKED_EXISTING_INSTALLATION", "FRESH_INSTALL_ELIGIBLE", "EXISTING_INSTALLATION", "RECONCILIATION_INCONCLUSIVE", "UNINSTALLED").contains(result.status()) ? result.status() : "INTERRUPTED_UNKNOWN";
            // Transport result text is not persisted. Only fixed coordinator-owned codes are public.
            String code=Set.of("LOCAL_SERVICE_VERIFIED_REGISTRATION_UNBOUND","REINSTALL_LOCALLY_VERIFIED",
                    "UNINSTALLED_CLEAN","UNINSTALLED_WITH_RETAINED_RESIDUALS","UNINSTALLED_WITH_CONFIG_BACKUP",
                    "RESIDUAL_PATH_REQUIRES_MANUAL_CLEANUP","TAKEOVER_UNSUPPORTED_INSTALLATION",
                    "TAKEOVER_INIT_SCRIPT","TAKEOVER_SYSTEMD_DROP_IN",
                    "READ_ONLY_INSPECTION_COMPLETE","EXISTING_INSTALLATION").contains(result.code())?result.code():outcome;
            finishCurrent(id,token,outcome,code);
        } catch (Exception ex) {
            String outcome=context!=null && context.operation.equals("INSPECT")?"RECONCILIATION_INCONCLUSIVE":context!=null&&!context.mutated()?"FAILED":"INTERRUPTED_UNKNOWN";
            log.warn("Provision attempt {} ({}) failed: {} {}", id,
                    context == null ? "unknown" : context.operation, ex.getClass().getSimpleName(), ex.getMessage());
            finishCurrent(id,token,outcome,ProvisionFailure.classify(ex));
        } finally {
            if(context!=null)context.cancel();
            contexts.remove(id);pendingManagedSuccess.remove(id);
            running.remove(id);
            tx.executeWithoutResult(status->jdbc.update("UPDATE host_credential SET active_attempt_id=NULL WHERE active_attempt_id=? AND EXISTS(SELECT 1 FROM host_provision_attempt WHERE id=? AND finished_at IS NOT NULL)",id,id));
        }
    }

    private void step(String id,String token,String stage) {
        if(!Set.of("PREFLIGHT","CONNECTING","CHECKING_TARGET","UPLOADING","INSTALLING","STARTING","VERIFYING","UNINSTALLING").contains(stage)) throw new IllegalStateException("INVALID_STAGE");
        tx.executeWithoutResult(status->{
            requireOwner();
            var rows=jdbc.queryForList("SELECT initiated_by FROM host_provision_attempt WHERE id=? AND claim_token=? AND finished_at IS NULL AND deadline_at>? FOR UPDATE",id,token,Timestamp.from(Instant.now()));
            if(rows.isEmpty())throw new IllegalStateException("ATTEMPT_FENCED");
            userRepository.findByIdForUpdate(((Number)rows.get(0).get("initiated_by")).longValue())
                    .filter(u->Integer.valueOf(1).equals(u.getStatus())).orElseThrow(()->new BusinessException(401,"ACTIVE_USER_REQUIRED"));
            Instant now = Instant.now();
            jdbc.update("UPDATE host_provision_attempt SET stage_log=CASE WHEN status<>? AND LENGTH(stage_log)<16000 THEN CONCAT(stage_log,?) ELSE stage_log END,status=?,summary=?,updated_at=? WHERE id=? AND claim_token=? AND finished_at IS NULL",stage,"\n"+now+" "+stage,stage,stage,Timestamp.from(now),id,token);
        });
    }
    private void managedChange(String id,String token,AttemptContext.ManagedChange change){
        tx.executeWithoutResult(status->{
            requireOwner();
            var attempts=jdbc.queryForList("SELECT credential_id,target_revision,initiated_by FROM host_provision_attempt WHERE id=? AND claim_token=? AND finished_at IS NULL AND deadline_at>? FOR UPDATE",id,token,Timestamp.from(Instant.now()));
            if(attempts.size()!=1)throw new IllegalStateException("MANAGED_ATTEMPT_FENCED");
            var attempt=attempts.get(0);
            userRepository.findByIdForUpdate(((Number)attempt.get("initiated_by")).longValue()).filter(u->Integer.valueOf(1).equals(u.getStatus()))
                    .orElseThrow(()->new BusinessException(401,"ACTIVE_USER_REQUIRED"));
            if(change.prepared()!=null){
                var p=change.prepared();
                jdbc.update("INSERT INTO host_managed_install(id,credential_id,attempt_id,install_nonce,target_revision,agent_id,arch,host_key_sha256,binary_sha256,config_sha256,unit_sha256,unit_path,inventory_json,lifecycle,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,'PREPARED',CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))",
                        change.installId(),attempt.get("credential_id"),id,p.get("nonce"),attempt.get("target_revision"),p.get("agent"),p.get("arch"),p.get("key"),p.get("binary"),p.get("config"),p.get("unit"),p.get("unitPath"),p.get("inventory"));
            }else{
                if(Set.of("INSTALLED","UNINSTALLED_RESIDUALS").contains(change.nextLifecycle())){
                    // Observation is not eligibility. Commit this change with terminal attempt below.
                    var rows=jdbc.queryForList("SELECT id FROM host_managed_install WHERE id=? AND credential_id=? AND revision=? AND lifecycle=? AND target_revision=? FOR UPDATE",change.installId(),attempt.get("credential_id"),change.expectedRevision(),change.expectedLifecycle(),attempt.get("target_revision"));
                    if(rows.size()!=1)throw new IllegalStateException("MANAGED_INSTALL_FENCED");
                    pendingManagedSuccess.put(id,change);
                    return;
                }
                int updated=jdbc.update("UPDATE host_managed_install SET lifecycle=?,binary_sha256=COALESCE(?,binary_sha256),revision=revision+1,updated_at=CURRENT_TIMESTAMP(6) WHERE id=? AND credential_id=? AND revision=? AND lifecycle=? AND target_revision=?",change.nextLifecycle(),change.binarySha(),change.installId(),attempt.get("credential_id"),change.expectedRevision(),change.expectedLifecycle(),attempt.get("target_revision"));
                if(updated!=1)throw new IllegalStateException("MANAGED_INSTALL_FENCED");
            }
        });
    }
    private void finishCurrent(String id,String token,String outcome,String code) {
        var rows=jdbc.queryForList("SELECT status FROM host_provision_attempt WHERE id=? AND claim_token=? AND finished_at IS NULL",id,token);
        if(!rows.isEmpty())finish(id,(String)rows.get(0).get("status"),token,outcome,code);
    }

    private void finish(String id, String expected, String token, String outcome, String code) {
        tx.executeWithoutResult(status -> finishInTransaction(id, expected, token, outcome, code));
        retryAudit(id);
    }

    private void finishInTransaction(String id, String expected, String token, String outcome, String code) {
        var staged=pendingManagedSuccess.get(id);
        boolean successful=Set.of("INSTALLED_UNVERIFIED","INSTALLED_VERIFIED","UNINSTALLED").contains(outcome);
        if(successful){
            var attempt=jdbc.queryForList("SELECT id,reconnect_verified_at FROM host_provision_attempt WHERE id=? AND claim_token=? AND finished_at IS NULL AND deadline_at>? FOR UPDATE",id,token,Timestamp.from(Instant.now()));
            if(attempt.isEmpty())return;
            if ("INSTALLED_UNVERIFIED".equals(outcome)) {
                var verified = jdbc.queryForList("SELECT id FROM host_managed_install "
                        + "WHERE attempt_id=? AND registration_verified_at IS NOT NULL FOR UPDATE", id);
                if (!verified.isEmpty() || attempt.get(0).get("reconnect_verified_at") != null) {
                    outcome = "INSTALLED_VERIFIED";
                    code = "REGISTRATION_VERIFIED";
                }
            }
            if(staged!=null){
                int changed=jdbc.update("UPDATE host_managed_install SET lifecycle=?,binary_sha256=COALESCE(?,binary_sha256),"
                        + "config_sha256=COALESCE(?,config_sha256),revision=revision+1,updated_at=CURRENT_TIMESTAMP(6) "
                        + "WHERE id=? AND revision=? AND lifecycle=?",staged.nextLifecycle(),staged.binarySha(),staged.configSha(),
                        staged.installId(),staged.expectedRevision(),staged.expectedLifecycle());
                if(changed!=1)throw new IllegalStateException("MANAGED_TERMINAL_FENCED");
            }
        }
        Instant finishedAt = Instant.now();
        Timestamp finished = Timestamp.from(finishedAt);
        int changed = jdbc.update("UPDATE host_provision_attempt SET status=?,summary=?,stage_log=CONCAT(stage_log,?),updated_at=?,finished_at=?,audit_pending=1 WHERE id=? AND status=? AND (claim_token=? OR (claim_token IS NULL AND ? IS NULL)) AND finished_at IS NULL",
                outcome, code, "\n" + finishedAt+" "+code, finished, finished, id, expected, token, token);
        if(successful && changed!=1)throw new IllegalStateException("TERMINAL_ATTEMPT_CAS_FAILED");
        if (changed == 1) {
            pendingManagedSuccess.remove(id);
            if(outcome.equals("INTERRUPTED_UNKNOWN"))jdbc.update("UPDATE host_managed_install SET lifecycle='UNKNOWN',updated_at=CURRENT_TIMESTAMP(6) WHERE (attempt_id=? OR id IN (SELECT managed_install_id FROM host_provision_attempt WHERE id=?)) AND lifecycle IN ('PREPARED','OPERATING')",id,id);
            jdbc.update("UPDATE host_credential SET provision_status=?,archived_at=CASE WHEN ?='UNINSTALLED' "
                    + "THEN COALESCE(archived_at,CURRENT_TIMESTAMP(6)) ELSE archived_at END WHERE active_attempt_id=?",
                    outcome, outcome, id);
            jdbc.update("UPDATE host_credential SET eligible_revision=CASE WHEN ?='FRESH_INSTALL_ELIGIBLE' THEN target_revision ELSE NULL END,inspected_at=CURRENT_TIMESTAMP(6) WHERE active_attempt_id=?",outcome,id);
            if(!running.containsKey(id))jdbc.update("UPDATE host_credential SET active_attempt_id=NULL WHERE active_attempt_id=?",id);
            if (!outcome.equals("UNINSTALLED")) {
                jdbc.update("UPDATE agent SET lifecycle_state=NULL WHERE lifecycle_state='DELETING' AND id IN ("
                        + "SELECT i.agent_id FROM host_provision_attempt a JOIN host_managed_install i ON i.id=a.managed_install_id "
                        + "JOIN host_credential c ON c.id=a.credential_id WHERE a.id=? AND a.operation='UNINSTALL' "
                        + "AND c.latest_attempt_id=a.id)", id);
            }
            if(notifications!=null){
                Long actor=jdbc.queryForObject("SELECT initiated_by FROM host_provision_attempt WHERE id=?",Long.class,id);
                Long credential=jdbc.queryForObject("SELECT credential_id FROM host_provision_attempt WHERE id=?",Long.class,id);
                String target=jdbc.queryForObject("SELECT ip FROM host_credential WHERE id=?",String.class,credential);
                String operation=jdbc.queryForObject("SELECT operation FROM host_provision_attempt WHERE id=?",String.class,id);
                boolean routineInspection="INSPECT".equals(operation) && Set.of("FRESH_INSTALL_ELIGIBLE","EXISTING_INSTALLATION").contains(outcome);
                if (!routineInspection) {
                    notifyOperation(actor, credential, id, operation, target, outcome);
                }
            }
        }
    }


    private void notifyOperation(Long actor, Long credential, String attempt, String operation, String address, String status) {
        boolean uninstall = "UNINSTALL".equals(operation);
        notifications.hostOperation(actor, uninstall ? "HOST_UNINSTALL" : "HOST_DEPLOY",
                "action=" + operation + " target=" + address + " status=" + status,
                (uninstall ? "host-uninstall:" : "host-deploy:") + attempt,
                "hp:" + credential + ":" + attempt);
    }

    private void retryAudit(String id) {
        try {
            tx.executeWithoutResult(status -> {
                var rows = jdbc.queryForList("SELECT initiated_by,actor_name,status,summary FROM host_provision_attempt WHERE id=? AND audit_pending=1 AND finished_at IS NOT NULL FOR UPDATE", id);
                if (rows.isEmpty()) return;
                var row = rows.get(0);
                String outcome = (String) row.get("status");
                String result = switch (outcome) {
                    case "INSTALLED_UNVERIFIED", "INSTALLED_VERIFIED", "UNINSTALLED", "FRESH_INSTALL_ELIGIBLE", "EXISTING_INSTALLATION" -> "success";
                    case "FAILED", "BLOCKED_EXISTING_INSTALLATION" -> "failure";
                    default -> "unknown";
                };
                audit.logSync(((Number) row.get("initiated_by")).longValue(), (String) row.get("actor_name"), "HOST_PROVISION_FINISHED", "host_provision_attempt", id, "status=" + outcome + ", summary=" + row.get("summary"), null, result);
                jdbc.update("UPDATE host_provision_attempt SET audit_pending=0 WHERE id=? AND audit_pending=1", id);
            });
        } catch (RuntimeException unavailable) { /* Durable outcome stays terminal; retry only audit. */ }
    }

    @Scheduled(fixedDelay = 10000)
    public void reconcileDeadlinesAndAudit() {
        if (!ready) return;
        if(!ownership.valid()){ready=false;contexts.values().forEach(AttemptContext::cancel);stopWorkers();return;}
        var rows = jdbc.queryForList("SELECT id,status,claim_token FROM host_provision_attempt WHERE owner_id=? AND finished_at IS NULL AND deadline_at<=?", owner,Timestamp.from(Instant.now()));
        for (var row : rows) {
            String id = (String) row.get("id");
            finish(id, (String) row.get("status"), (String) row.get("claim_token"), "INTERRUPTED_UNKNOWN", "DEADLINE_OUTCOME_UNKNOWN");
            var context=contexts.get(id); if(context!=null)context.cancel();
            var future = running.get(id);
            if (future != null) {
                future.cancel(true);
                executor.remove(future);
            }
            if(context==null&&"QUEUED".equals(row.get("status"))){
                running.remove(id);
                tx.executeWithoutResult(status->jdbc.update("UPDATE host_credential SET active_attempt_id=NULL WHERE active_attempt_id=? AND EXISTS(SELECT 1 FROM host_provision_attempt WHERE id=? AND claim_token IS NULL AND finished_at IS NOT NULL)",id,id));
            }
        }
        jdbc.queryForList("SELECT id FROM host_provision_attempt WHERE audit_pending=1 AND finished_at IS NOT NULL").forEach(row -> retryAudit((String) row.get("id")));
    }

    public Map<String, Object> metadata(Long credential) {
        var rows = jdbc.queryForList("SELECT c.archived_at,c.target_revision,c.eligible_revision,c.inspected_at,a.id,a.operation,a.summary FROM host_credential c LEFT JOIN host_provision_attempt a ON a.id=c.latest_attempt_id WHERE c.id=?", credential);
        return rows.isEmpty() ? Map.of() : rows.get(0);
    }

    private static final String CURRENT_LINKS = """
            FROM host_managed_install i JOIN agent a ON a.id=i.agent_id
            JOIN host_credential c ON c.id=i.credential_id
            WHERE i.credential_id=? AND i.target_revision=c.target_revision
              AND i.lifecycle IN ('INSTALLED','PREPARED','OPERATING','UNKNOWN','UNINSTALLED_RESIDUALS')
            """;

    /** Even a collation alias is enough to block replacement, never to disclose a host. */
    public boolean hasPossibleLink(Long credential) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 " + CURRENT_LINKS + ")",
                Boolean.class, credential));
    }

    /** Rank only exact links on the credential's current revision, as in the saved-target list. */
    public String linkedAgentId(Long credential) {
        if (credential == null) return null;
        var rows = jdbc.queryForList("SELECT i.agent_id " + CURRENT_LINKS + """
                AND OCTET_LENGTH(a.id)=OCTET_LENGTH(i.agent_id)
                AND CAST(a.id AS BINARY(256))=CAST(i.agent_id AS BINARY(256))
                ORDER BY i.created_at DESC,i.id DESC LIMIT 1
                """, String.class, credential);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** One installed managed installation owned by this credential, if unique. */
    public boolean hasInstalledManagedInstall(Long credential) {
        if (credential == null) return false;
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM host_managed_install "
                + "WHERE credential_id=? AND lifecycle='INSTALLED'", Integer.class, credential);
        return count != null && count == 1;
    }

    /** Resolve the one unarchived managed credential owned by an Agent. */
    public Long managedCredentialForAgent(String agentId) {
        if (agentId == null || agentId.isBlank()) return null;
        var rows = jdbc.queryForList("SELECT i.credential_id FROM host_managed_install i "
                + "JOIN host_credential c ON c.id=i.credential_id WHERE i.agent_id=? "
                + "AND i.lifecycle='INSTALLED' AND c.archived_at IS NULL "
                + "ORDER BY i.created_at DESC,i.id DESC LIMIT 2", agentId);
        if (rows.size() != 1) return null;
        return ((Number) rows.get(0).get("credential_id")).longValue();
    }

    /** A busy, ambiguous, stale or uncertain installation never becomes manual reinstall. */
    public Long reinstallCredentialForAgent(String agentId) {
        var rows = jdbc.queryForList("SELECT i.credential_id,i.lifecycle,i.target_revision AS install_revision,"
                + "c.target_revision,c.archived_at,c.active_attempt_id FROM host_managed_install i "
                + "JOIN host_credential c ON c.id=i.credential_id WHERE i.agent_id=? "
                + "AND i.lifecycle IN ('PREPARED','INSTALLED','OPERATING','UNKNOWN')", agentId);
        if (rows.isEmpty()) return null;
        var row = rows.get(0);
        if (rows.size() != 1 || !"INSTALLED".equals(row.get("lifecycle")) || row.get("archived_at") != null
                || !row.get("install_revision").equals(row.get("target_revision"))) {
            throw BusinessException.coded(409, "PROVEN_MANAGED_INSTALL_REQUIRED");
        }
        if (row.get("active_attempt_id") != null) throw BusinessException.coded(409, "PROVISION_ALREADY_ACTIVE");
        return ((Number) row.get("credential_id")).longValue();
    }

    /** Blocking terminal wait for a foreground uninstall request. */
    public String awaitTerminal(String attemptId, long timeoutMillis) {
        if (attemptId == null || attemptId.isBlank()) throw new BusinessException(404, "ATTEMPT_NOT_FOUND");
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        var terminal = Set.of("UNINSTALLED", "FAILED", "INTERRUPTED_UNKNOWN", "CANCELLED",
                "INSTALLED_UNVERIFIED", "INSTALLED_VERIFIED", "BLOCKED_EXISTING_INSTALLATION", "FRESH_INSTALL_ELIGIBLE",
                "EXISTING_INSTALLATION", "RECONCILIATION_INCONCLUSIVE");
        while (System.nanoTime() < deadline) {
            var rows = jdbc.queryForList("SELECT status FROM host_provision_attempt WHERE id=?", attemptId);
            if (rows.isEmpty()) throw new BusinessException(404, "ATTEMPT_NOT_FOUND");
            String status = (String) rows.get(0).get("status");
            if (terminal.contains(status)) return status;
            try {
                Thread.sleep(200);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new BusinessException(503, "UNINSTALL_INTERRUPTED");
            }
        }
        throw new BusinessException(504, "UNINSTALL_TIMEOUT");
    }

    public void archive(Long credential) {
        archive(credential, tx, () -> { });
    }

    public void archiveLinked(Long credential, Runnable persistReference) {
        requireReferenceTransaction();
        archive(credential, new TransactionTemplate(tx.getTransactionManager()), persistReference);
    }

    private void archive(Long credential, TransactionTemplate transaction, Runnable persistReference) {
        Long actor = users.requireActive(SecurityContextHolder.getContext().getAuthentication()).getId();
        transaction.executeWithoutResult(status -> {
            requireOwner();
            var user = userRepository.findByIdForUpdate(actor).filter(u -> Integer.valueOf(1).equals(u.getStatus())).orElseThrow(() -> new BusinessException(401, "ACTIVE_USER_REQUIRED"));
            var rows = jdbc.queryForList("SELECT active_attempt_id,lifecycle_session_id FROM host_credential WHERE id=? FOR UPDATE", credential);
            if (rows.isEmpty()) throw new BusinessException(404, "TARGET_NOT_FOUND");
            if (rows.get(0).get("active_attempt_id") != null || rows.get(0).get("lifecycle_session_id") != null)
                throw BusinessException.coded(409, "PROVISION_ALREADY_ACTIVE");
            persistReference.run();
            jdbc.update("UPDATE host_credential SET archived_at=CURRENT_TIMESTAMP(6) WHERE id=?", credential);
            audit.logSync(actor, user.getUsername(), "HOST_CREDENTIAL_ARCHIVED", "host_credential", credential.toString(), "ARCHIVED", null, "success");
        });
    }

    public record Confirmation(String id,String operation,String installId,long installRevision,long targetRevision,String artifactSha256,Instant expiresAt){}
    public Confirmation prepareConfirmation(Long credential,String operation){
        return prepareConfirmation(credential,operation,tx);
    }

    public Confirmation prepareLinkedConfirmation(Long credential,String operation){
        requireReferenceTransaction();
        return prepareConfirmation(credential,operation,new TransactionTemplate(tx.getTransactionManager()));
    }

    public String consumeLinkedConfirmation(Long credential, Confirmation confirmation,
                                            java.util.function.Consumer<String> persistReference) {
        requireReferenceTransaction();
        return queue(credential, confirmation.operation(), confirmation.id(),
                new TransactionTemplate(tx.getTransactionManager()), persistReference);
    }

    private static void requireReferenceTransaction() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("PROVISION_REFERENCE_TRANSACTION_REQUIRED");
        }
    }

    private Confirmation prepareConfirmation(Long credential,String operation,TransactionTemplate transaction){
        if(!Set.of("REINSTALL","UNINSTALL").contains(operation))throw new BusinessException(400,"INVALID_MANAGED_OPERATION");
        var actor=users.requireActive(SecurityContextHolder.getContext().getAuthentication());
        String sha="";
        if(operation.equals("REINSTALL")){
            var installations=jdbc.queryForList("SELECT arch FROM host_managed_install WHERE credential_id=? AND lifecycle='INSTALLED'",credential);
            if (installations.size() != 1) throw BusinessException.coded(409, "PROVEN_MANAGED_INSTALL_REQUIRED");
            try{sha=artifacts.load(settings.freeze(),(String)installations.get(0).get("arch")).sha256();}
            catch (Exception unavailable) { throw BusinessException.coded(503, "APPROVED_ARTIFACT_REQUIRED"); }
        }
        String digest=sha;
        return transaction.execute(status->{
            requireOwner();
            userRepository.findByIdForUpdate(actor.getId()).filter(u->Integer.valueOf(1).equals(u.getStatus()))
                    .orElseThrow(()->new BusinessException(401,"ACTIVE_USER_REQUIRED"));
            var rows=jdbc.queryForList("SELECT i.id,i.revision,c.target_revision,c.active_attempt_id FROM host_managed_install i JOIN host_credential c ON c.id=i.credential_id WHERE c.id=? AND c.archived_at IS NULL AND i.lifecycle='INSTALLED' ORDER BY i.created_at DESC FOR UPDATE",credential);
            if (rows.size() != 1) throw BusinessException.coded(409, "PROVEN_MANAGED_INSTALL_REQUIRED");
            var row=rows.get(0);
            if (row.get("active_attempt_id") != null) throw BusinessException.coded(409, "PROVISION_ALREADY_ACTIVE");
            String id=UUID.randomUUID().toString();Instant expiry=Instant.now().plusSeconds(600).truncatedTo(java.time.temporal.ChronoUnit.MICROS);
            jdbc.update("INSERT INTO host_provision_confirmation(id,actor_id,credential_id,install_id,install_revision,target_revision,operation,artifact_sha256,expires_at) VALUES(?,?,?,?,?,?,?,?,?)",id,actor.getId(),credential,row.get("id"),row.get("revision"),row.get("target_revision"),operation,digest,Timestamp.from(expiry));
            audit.logSync(actor.getId(),actor.getUsername(),"HOST_MANAGED_INTENT","host_provision_confirmation",id,operation,null,"success");
            return new Confirmation(id,operation,(String)row.get("id"),((Number)row.get("revision")).longValue(),((Number)row.get("target_revision")).longValue(),digest,expiry);
        });
    }
    public String consumeConfirmation(Long credential,String confirmation){
        var actor=users.requireActive(SecurityContextHolder.getContext().getAuthentication());
        var rows=jdbc.queryForList("SELECT operation FROM host_provision_confirmation WHERE id=? AND actor_id=? AND credential_id=?",confirmation,actor.getId(),credential);
        if (rows.isEmpty()) throw BusinessException.coded(409, "CONFIRMATION_INVALID_OR_EXPIRED");
        return queue(credential,(String)rows.get(0).get("operation"),confirmation);
    }

    public java.util.List<com.easyshell.server.model.vo.HostProvisionAttemptVO> history(Long credential,int limit,String before){
        users.requireActive(SecurityContextHolder.getContext().getAuthentication());
        if(limit<1||limit>100)throw new BusinessException(400,"INVALID_HISTORY_LIMIT");
        if(before!=null&&!before.matches("[a-f0-9-]{36}"))throw new BusinessException(400,"INVALID_HISTORY_CURSOR");
        if(jdbc.queryForObject("SELECT COUNT(*) FROM host_credential WHERE id=?",Integer.class,credential)==0)throw new BusinessException(404,"TARGET_NOT_FOUND");
        String clause=before==null?"":" AND (created_at<(SELECT created_at FROM host_provision_attempt WHERE id=? AND credential_id=?) OR (created_at=(SELECT created_at FROM host_provision_attempt WHERE id=? AND credential_id=?) AND id<?))";
        Object[] args=before==null?new Object[]{credential,limit}:new Object[]{credential,before,credential,before,credential,before,limit};
        return jdbc.queryForList("SELECT * FROM host_provision_attempt WHERE credential_id=?"+clause+" ORDER BY created_at DESC,id DESC LIMIT ?",args).stream().map(this::present).toList();
    }
    public com.easyshell.server.model.vo.HostProvisionAttemptVO detail(Long credential,String attempt){
        users.requireActive(SecurityContextHolder.getContext().getAuthentication());
        var rows=jdbc.queryForList("SELECT * FROM host_provision_attempt WHERE id=? AND credential_id=?",attempt,credential);
        if(rows.isEmpty())throw new BusinessException(404,"ATTEMPT_NOT_FOUND");
        return present(rows.get(0));
    }
    private com.easyshell.server.model.vo.HostProvisionAttemptVO present(Map<String,Object> row){
        var events=new java.util.ArrayList<com.easyshell.server.model.vo.HostProvisionAttemptVO.StageEvent>();
        for(String line:((String)row.get("stage_log")).split("\n")){
            String[] parts=line.split(" ",2);
            try{if(parts.length==2)events.add(new com.easyshell.server.model.vo.HostProvisionAttemptVO.StageEvent(Instant.parse(parts[0]),parts[1]));}catch(Exception ignored){}
        }
        return new com.easyshell.server.model.vo.HostProvisionAttemptVO((String)row.get("id"),((Number)row.get("credential_id")).longValue(),((Number)row.get("initiated_by")).longValue(),(String)row.get("actor_name"),(String)row.get("operation"),((Number)row.get("target_revision")).longValue(),(String)row.get("status"),(String)row.get("summary"),(String)row.get("finalize_state"),
                row.get("finalize_attempts")==null?0:((Number)row.get("finalize_attempts")).intValue(),
                (String)row.get("finalize_error"),instant(row.get("created_at")),instant(row.get("updated_at")),instant(row.get("deadline_at")),instant(row.get("finished_at")),((Number)row.get("audit_pending")).intValue()!=0,java.util.List.copyOf(events));
    }
    private Instant instant(Object timestamp){return timestamp==null?null:((Timestamp)timestamp).toInstant();}

    private void stopWorkers() {
        for (Runnable task : executor.shutdownNow()) {
            if (task instanceof FutureTask<?> future) {
                future.cancel(false);
                running.values().remove(future);
            }
        }
    }

    @PreDestroy public synchronized void close() {
        ready=false; contexts.values().forEach(AttemptContext::cancel); stopWorkers();
        try {
            if(executor.awaitTermination(35,TimeUnit.SECONDS)) ownership.close();
            else throw new IllegalStateException("Provision workers still alive: ownership retained; process must stop");
        } catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException("Ownership retained while workers may be alive");}
    }
}
