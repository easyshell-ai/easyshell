package com.easyshell.server.ai.team.runtime;

import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.team.execution.TeamExecutionTypes.WorkRef;
import com.easyshell.server.ai.team.model.*;
import com.easyshell.server.ai.team.entity.TeamTypes.ModelPhase;
import com.easyshell.server.ai.team.entity.TeamTypes.MissingReason;
import com.easyshell.server.ai.team.execution.TeamConsultationPorts;
import com.easyshell.server.ai.team.execution.contract.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import static com.easyshell.server.ai.team.runtime.TeamRuntimePolicy.*;
import static com.easyshell.server.ai.team.runtime.ConsultationInputStore.*;
import static com.easyshell.server.ai.team.runtime.ConsultationCaptureAuthority.*;

/** B3 immutable input builder only. Execution owns decisions, child admission, budget reservation and permits. */
public final class ConsultationRuntimeInputs implements TeamConsultationPorts.Inputs {
    public record FrozenPhaseDescriptor(String identityId, String templateRef, String templateVersion,
            String templateText, FixedModelConfiguration configuration, String tokenCounterId, TeamBudgetMode budgetMode) {
        public FrozenPhaseDescriptor(String identityId, String templateRef, String templateVersion,
                String templateText, FixedModelConfiguration configuration, String tokenCounterId) {
            this(identityId, templateRef, templateVersion, templateText, configuration, tokenCounterId, TeamBudgetMode.STRICT);
        }
        public FrozenPhaseDescriptor { if (budgetMode == null) budgetMode = TeamBudgetMode.STRICT; }
    }
    public record FrozenPlanningInput(int contextVersion, TeamRuntimeInputs.InputDocument i0,
            FrozenPhaseDescriptor planning, FrozenPhaseDescriptor resource, FrozenPhaseDescriptor safety,
            FrozenPhaseDescriptor summary) {}
    public record InputEnvelope(int contextVersion, TeamRuntimeInputs.InputDocument document, FrozenPlanningInput planning) {}
    public record BoundEnvelope(int contextVersion, TeamRuntimeInputs.InputDocument document, FrozenPlanningInput planning,
            FrozenBoundFacts facts, String filteredFactsJson, String factsDigest,
            com.easyshell.server.ai.team.execution.TeamExecutionTypes.BoundReadCaptureRef captureRef) {}
    private static final String PLANNING_PROTOCOL = "\nReturn exactly one JSON object: {\"type\":\"DIRECT\",\"answer\":\"...\"} "
            + "or {\"type\":\"CONSULT\",\"resourceQuestion\":\"...\",\"safetyQuestion\":\"...\"}. "
            + "Both consultation questions are mandatory. No other fields, tools, identities or trusted facts.";
    public record ExpertContext(int schemaVersion, String rootInputId, TeamRuntimeInputs.InputDocument i0,
                                Expert expert, String question) {}
    public record SummaryContext(int schemaVersion, String rootInputId, TeamRuntimeInputs.InputDocument i0,
                                 Slot operations, Slot security) {}
    private final ConsultationRuntimePolicy policy;
    private final RuntimeTrustedCatalog catalog;
    private final ConsultationCaptureAuthority authority;
    private final ConsultationInputStore store;
    private final SensitiveDataFilter filter;
    private final ObjectMapper json;
    private final Clock clock;
    private final TeamRuntimePolicy.Options limits;
    private final TransactionTemplate mandatory;

    public ConsultationRuntimeInputs(ConsultationRuntimePolicy policy, RuntimeTrustedCatalog catalog,
            ConsultationCaptureAuthority authority, ConsultationInputStore store, SensitiveDataFilter filter,
            ObjectMapper json, Clock clock, TeamRuntimePolicy.Options limits, PlatformTransactionManager transactions) {
        this.policy = Objects.requireNonNull(policy); this.catalog = Objects.requireNonNull(catalog);
        this.authority = Objects.requireNonNull(authority); this.store = Objects.requireNonNull(store);
        this.filter = Objects.requireNonNull(filter); this.json = Objects.requireNonNull(json);
        this.clock = Objects.requireNonNull(clock); this.limits = Objects.requireNonNull(limits);
        mandatory = new TransactionTemplate(Objects.requireNonNull(transactions));
        mandatory.setPropagationBehavior(TransactionDefinition.PROPAGATION_MANDATORY);
    }
    public PhaseInput capturePlanning(WorkRef root, long sourceMessageId) {
        return mandatory.execute(status -> {
            writable(); var source = authority.planning(root, sourceMessageId);
            require(source.source().sourceMessageId() == sourceMessageId, "INVALID_SOURCE_MESSAGE");
            require(ProfessionalRegistration.IDENTITY_ID.equals(source.source().coordinatorIdentityId()), "COORDINATOR_INELIGIBLE");
            var coordinator = freeze(ProfessionalRegistration.coordinator());
            var planner = new FrozenPhaseDescriptor(coordinator.identityId(), coordinator.templateRef(), coordinator.templateVersion(),
                    coordinator.templateText() + PLANNING_PROTOCOL, coordinator.configuration(), coordinator.tokenCounterId(), coordinator.budgetMode());
            var resource = freeze(ProfessionalRegistration.operations());
            var safety = freeze(ProfessionalRegistration.security());
            var turns = source.frozenHistory().stream().map(t -> new TeamModelAdapter.Turn(t.role(), safe(t.text()))).toList();
            require(!turns.isEmpty() && turns.get(turns.size() - 1).role() == TeamModelAdapter.Role.USER, "INVALID_HISTORY");
            var i0 = new TeamRuntimeInputs.InputDocument(coordinator.templateText(), turns);
            var frozen = new FrozenPlanningInput(1, i0, planner, resource, safety, coordinator);
            return persist(root, ModelPhase.PLANNING, null, source.source(), source.source().coordinatorParticipantId(),
                    ProfessionalRegistration.coordinator(), new TeamRuntimeInputs.InputDocument(planner.templateText(), turns),
                    source.availableRootTokens(), null, null, null, null, null, planner, frozen);
        });
    }
    public PhaseInput capturePlanning(WorkRef root, long sourceMessageId, BoundCapture capture) {
        return mandatory.execute(status -> {
            writable();
            require(capture != null && capture.scope().root().equals(root) && capture.sourceMessageId() == sourceMessageId,
                    "BOUND_CAPTURE_MISMATCH");
            var coordinator = freeze(ProfessionalRegistration.coordinator());
            var planner = new FrozenPhaseDescriptor(coordinator.identityId(), coordinator.templateRef(), coordinator.templateVersion(),
                    coordinator.templateText() + PLANNING_PROTOCOL, coordinator.configuration(), coordinator.tokenCounterId(), coordinator.budgetMode());
            // Only current USER + filtered facts. Internal scope/actor/source IP never enter model data.
            String data = encode(Map.of("currentUserText", capture.currentUserText(), "facts", capture.facts()));
            var turns = List.of(new TeamModelAdapter.Turn(TeamModelAdapter.Role.USER, data));
            var frozen = new FrozenPlanningInput(1, new TeamRuntimeInputs.InputDocument(coordinator.templateText(), turns), planner,
                    freeze(ProfessionalRegistration.operations()), freeze(ProfessionalRegistration.security()), coordinator);
            var source = authority.planning(root, sourceMessageId);
            require(source.source().sourceMessageId() == capture.sourceMessageId()
                    && source.source().messageCutoffSeq() == capture.sourceMessageSeq()
                    && ProfessionalRegistration.IDENTITY_ID.equals(source.source().coordinatorIdentityId()), "BOUND_CAPTURE_MISMATCH");
            return persist(root, ModelPhase.PLANNING, null, source.source(), source.source().coordinatorParticipantId(),
                    ProfessionalRegistration.coordinator(), new TeamRuntimeInputs.InputDocument(planner.templateText(), turns), source.availableRootTokens(),
                    null, null, null, null, null, planner, frozen, capture);
        });
    }
    /** Read-only verification of EXACT stored phase. Never rebuilds context from mutable conversation. */
    public PhaseInput verified(WorkRef work, ModelPhase phase) {
        policy.requireEnabled();
        require(TransactionSynchronizationManager.isActualTransactionActive(), "RUNTIME_TRANSACTION_REQUIRED");
        require(phase != null && phase != ModelPhase.SINGLE, "CONSULTATION_PHASE_REQUIRED");
        var input = store.find(work, phase).orElseThrow(() -> failure("INPUT_NOT_FOUND"));
        var s = input.snapshot();
        require(input.phase() == phase && work.equals(s.work()) && (Integer.valueOf(2).equals(s.inputSchemaVersion()) || Integer.valueOf(3).equals(s.inputSchemaVersion()))
                && Integer.valueOf(1).equals(s.configSchemaVersion()) && digest(input, s).equals(s.inputDigest()), "INPUT_DIGEST_MISMATCH");
        var registration = phase == ModelPhase.EXPERT
                ? (ProfessionalRegistration.operations().identityId().equals(s.speakerAgentIdentityId())
                    ? ProfessionalRegistration.operations() : ProfessionalRegistration.security()) : ProfessionalRegistration.coordinator();
        require(registration.identityId().equals(s.speakerAgentIdentityId()) && registration.templateRef().equals(s.templateRef())
                && registration.templateVersion().equals(s.templateVersion()), "EXPERT_IDENTITY_MISMATCH");
        var config = decode(s.configJson(), FixedModelConfiguration.class); FixedModelConfigurationDigest.requireValid(config);
        require(config.configurationDigest().equals(s.configDigest()) && !"default".equalsIgnoreCase(config.model())
                && config.chatCompletionsPath().endsWith("/chat/completions") && catalog.credentialAvailable(config.credential()),
                "FIXED_CONFIGURATION_UNAVAILABLE");
        var envelope = envelope(input);
        var document = envelope.document();
        FrozenPhaseDescriptor descriptor;
        if (phase == ModelPhase.PLANNING) {
            var frozen = frozen(input);
            descriptor = frozen.planning();
            require(document.turns().equals(frozen.i0().turns()), "PLANNING_INPUT_MISMATCH");
        } else {
            var roots = store.find(new WorkRef(work.sessionId(), work.topicId(), phase == ModelPhase.SUMMARY ? work.workItemId()
                    : rootWorkId(input)), ModelPhase.PLANNING).orElseThrow(() -> failure("PLANNING_INPUT_NOT_FOUND"));
            require(roots.snapshot().id().equals(input.rootInputId()) && digest(roots, roots.snapshot()).equals(roots.snapshot().inputDigest()),
                    "PLANNING_INPUT_MISMATCH");
            var frozen = frozen(roots);
            require(Objects.equals(roots.snapshot().inputSchemaVersion(), s.inputSchemaVersion()), "INPUT_CONTEXT_VERSION_UNSUPPORTED");
            if (Integer.valueOf(3).equals(s.inputSchemaVersion())) {
                var original = boundEnvelope(roots); var inherited = boundEnvelope(input);
                require(original.captureRef().equals(inherited.captureRef()) && original.facts().equals(inherited.facts())
                        && original.filteredFactsJson().equals(inherited.filteredFactsJson()), "BOUND_FACTS_MISMATCH");
            }
            if (phase == ModelPhase.EXPERT) {
                require(document.turns().size() == 1 && document.turns().get(0).role() == TeamModelAdapter.Role.USER,
                        "INVALID_EXPERT_CONTEXT");
                var context = decode(document.turns().get(0).text(), ExpertContext.class);
                require(context.schemaVersion() == 1 && roots.snapshot().id().equals(context.rootInputId())
                        && frozen.i0().equals(context.i0()) && registration(context.expert()).equals(registration),
                        "INVALID_EXPERT_CONTEXT");
            }
            descriptor = phase == ModelPhase.SUMMARY ? frozen.summary()
                    : registration.identityId().equals(ProfessionalRegistration.operations().identityId()) ? frozen.resource() : frozen.safety();
        }
        validateDescriptor(descriptor, registration);
        require(descriptor.configuration().equals(config) && descriptor.templateText().equals(document.systemPrompt())
                && Objects.equals(descriptor.tokenCounterId(), s.tokenCounter()) && descriptor.budgetMode() == s.budgetMode(), "FROZEN_DESCRIPTOR_MISMATCH");
        require(document.systemPrompt() != null && !document.systemPrompt().isBlank() && !document.turns().isEmpty()
                && document.turns().size() <= 100 && document.systemPrompt().length()
                + document.turns().stream().mapToLong(t -> t.text().length()).sum() <= 64_000, "INPUT_TOO_LARGE");
        require(document.systemPrompt().equals(safe(document.systemPrompt()))
                && document.turns().stream().allMatch(t -> t.text().equals(safe(t.text()))), "UNSANITIZED_SNAPSHOT");
        if (s.budgetMode() == TeamBudgetMode.STRICT) {
            var counter = catalog.counter(config, s.tokenCounter()).orElseThrow(() -> failure("TOKEN_COUNTER_UNAVAILABLE"));
            require(Objects.equals(counter.id(), s.tokenCounter()), "TOKEN_COUNTER_UNAVAILABLE");
            long upper = counter.upperBound(config, document.systemPrompt(), document.turns());
            require(upper > 0 && Objects.equals(s.inputTokenCount(), upper) && s.maxInputTokens() != null && upper <= s.maxInputTokens(), "INVALID_INPUT_BUDGET");
        }
        require(Objects.equals(s.maxOutputTokens(), (long) config.maxOutputTokens()) && s.timeoutMillis() != null
                && s.timeoutMillis() > 0 && s.timeoutMillis() <= config.overallTimeout().toMillis(), "INVALID_INPUT_BUDGET");
        if (phase == ModelPhase.PLANNING) {
            require(input.rootInputId() == null && input.sourcePlanningCallId() == null && input.sourceDecisionDigest() == null
                    && input.consultationCallId() == null && input.slot1() == null && input.slot2() == null,
                    "PLANNING_INPUT_MISMATCH");
        } else {
            require(nonblank(input.rootInputId()) && nonblank(input.sourcePlanningCallId())
                    && nonblank(input.sourceDecisionDigest()), "PLANNING_INPUT_MISMATCH");
        }
        return input;
    }
    @Override public String createExpertInput(TeamConsultationPorts.ExpertInput command) {
        return captureExpert(command).snapshot().id();
    }
    public PhaseInput captureExpert(TeamConsultationPorts.ExpertInput command) {
        return mandatory.execute(status -> {
            writable(); var child = command.child(); var source = authority.expert(command); sameSessionTopic(child, source.root());
            planningSource(command.root(), command.initialSource(), command.sourcePlanningCall(), command.initialDecisionDigest());
            require(source.root().equals(command.root()) && source.admittedQuestion().equals(command.question())
                    && source.participantId().equals(command.expert().participantId())
                    && source.identityId().equals(command.expert().agentIdentityId()), "EXPERT_INPUT_MISMATCH");
            require(!child.equals(source.root()), "EXPERT_CHILD_REQUIRED");
            var root = planning(source.root(), source.source());
            require(root.snapshot().id().equals(command.initialSource().inputSnapshotId()), "PLANNING_INPUT_MISMATCH");
            var registration = registration(source.expert());
            require(registration.identityId().equals(source.identityId()), "EXPERT_IDENTITY_MISMATCH");
            var context = new ExpertContext(1, root.snapshot().id(), i0(root), source.expert(), question(source.admittedQuestion()));
            var frozen = frozen(root);
            var descriptor = source.expert() == Expert.OPERATIONS ? frozen.resource() : frozen.safety();
            var input = new TeamRuntimeInputs.InputDocument(descriptor.templateText(),
                    List.of(new TeamModelAdapter.Turn(TeamModelAdapter.Role.USER, encode(context))));
            return persist(child, ModelPhase.EXPERT, root.snapshot().id(), source.source(), source.participantId(), registration,
                    input, source.availableRootTokens(), command.consultationCallId(), command.sourcePlanningCall().callId(),
                    command.initialDecisionDigest(), null, null, descriptor, null);
        });
    }
    @Override public String createSummaryInput(TeamConsultationPorts.SummaryInput command) {
        return captureSummary(command).snapshot().id();
    }
    public PhaseInput captureSummary(TeamConsultationPorts.SummaryInput command) {
        return mandatory.execute(status -> {
            writable(); var rootWork = command.root(); var source = authority.summary(command);
            var root = store.find(rootWork, ModelPhase.PLANNING).orElseThrow(() -> failure("PLANNING_INPUT_NOT_FOUND"));
            // Validate I0 with its own original cutoff; SUMMARY has a separate reply-evidence cutoff.
            root = planning(rootWork, new Source(source.source().sourceMessageId(), root.snapshot().messageCutoffSeq(),
                    source.source().coordinatorParticipantId(), source.source().coordinatorIdentityId()));
            require(source.source().messageCutoffSeq() >= root.snapshot().messageCutoffSeq(), "SUMMARY_CUTOFF_INVALID");
            planningSource(rootWork, command.initialSource(), command.sourcePlanningCall(), command.initialDecisionDigest());
            require(command.advanceGuard() != null && rootWork.equals(command.advanceGuard().root()), "ROOT_ADVANCE_GUARD_REQUIRED");
            require(root.snapshot().id().equals(command.initialSource().inputSnapshotId()), "PLANNING_INPUT_MISMATCH");
            var operations = slot(rootWork, source.operations(), Expert.OPERATIONS);
            var security = slot(rootWork, source.security(), Expert.SECURITY);
            evidence(operations, command.resource()); evidence(security, command.safety());
            require(!operations.child().equals(security.child())
                    && !operations.participantId().equals(security.participantId()), "EXPERT_SLOTS_INVALID");
            var context = new SummaryContext(1, root.snapshot().id(), i0(root), operations, security);
            var descriptor = frozen(root).summary();
            var input = new TeamRuntimeInputs.InputDocument(descriptor.templateText(),
                    List.of(new TeamModelAdapter.Turn(TeamModelAdapter.Role.USER, encode(context))));
            return persist(rootWork, ModelPhase.SUMMARY, root.snapshot().id(), source.source(), source.source().coordinatorParticipantId(),
                    ProfessionalRegistration.coordinator(), input, source.availableRootTokens(), null,
                    command.sourcePlanningCall().callId(), command.initialDecisionDigest(), binding(operations), binding(security), descriptor, null);
        });
    }
    private Slot slot(WorkRef root, Slot slot, Expert expert) {
        require(slot != null && slot.expert() == expert && slot.child() != null && !root.equals(slot.child())
                && slot.participantId() != null && !slot.participantId().isBlank()
                && registration(expert).identityId().equals(slot.identityId()) && slot.outcome() != null, "EXPERT_SLOTS_INVALID");
        sameSessionTopic(root, slot.child());
        String q = question(slot.question());
        Reply reply = slot.reply();
        if (reply != null) {
            require(slot.outcome() == TerminalOutcome.SUCCEEDED && slot.missingReason() == null
                    && nonblank(reply.messageId()) && nonblank(reply.runId()) && nonblank(reply.callId()), "EXPERT_REPLY_INVALID");
            reply = new Reply(reply.messageId(), reply.runId(), reply.callId(), answer(reply.answer()));
        } else {
            require(slot.missingReason() != null && switch (slot.outcome()) {
                case SUCCEEDED -> false;
                case FAILED -> slot.missingReason() == MissingReason.FAILED;
                case UNKNOWN -> slot.missingReason() == MissingReason.REMOTE_UNKNOWN;
                case CANCELLED -> slot.missingReason() == MissingReason.CANCELLED;
            }, "EXPERT_MISSING_REASON_INVALID");
        }
        require(nonblank(slot.consultationCallId()), "EXPERT_SLOTS_INVALID");
        return new Slot(expert, slot.child(), slot.participantId(), slot.identityId(), q, slot.consultationCallId(), slot.outcome(), reply, slot.missingReason());
    }
    private PhaseInput planning(WorkRef root, Source source) {
        var input = store.find(root, ModelPhase.PLANNING).orElseThrow(() -> failure("PLANNING_INPUT_NOT_FOUND"));
        var s = input.snapshot();
        require(input.phase() == ModelPhase.PLANNING && root.equals(s.work()) && input.rootInputId() == null
                && Objects.equals(s.sourceMessageId(), source.sourceMessageId())
                && Objects.equals(s.messageCutoffSeq(), source.messageCutoffSeq())
                && Objects.equals(s.speakerParticipantId(), source.coordinatorParticipantId())
                && Objects.equals(s.speakerAgentIdentityId(), source.coordinatorIdentityId()), "PLANNING_INPUT_MISMATCH");
        require(digest(input, s).equals(s.inputDigest()), "INPUT_DIGEST_MISMATCH");
        var config = decode(s.configJson(), FixedModelConfiguration.class); FixedModelConfigurationDigest.requireValid(config);
        require(config.configurationDigest().equals(s.configDigest()), "INPUT_DIGEST_MISMATCH");
        var frozen = frozen(input);
        require(config.equals(frozen.planning().configuration())
                && envelope(input).document().systemPrompt().equals(frozen.planning().templateText())
                && envelope(input).document().turns().equals(frozen.i0().turns())
                && Objects.equals(s.tokenCounter(), frozen.planning().tokenCounterId()) && s.budgetMode() == frozen.planning().budgetMode(), "FROZEN_DESCRIPTOR_MISMATCH");
        return input;
    }
    private TeamRuntimeInputs.InputDocument i0(PhaseInput root) {
        return frozen(root).i0();
    }
    private PhaseInput persist(WorkRef work, ModelPhase phase, String rootId, Source source, String speaker,
            ProfessionalRegistration registration, TeamRuntimeInputs.InputDocument input, long rootAvailable,
            String consultationCallId, String planningCallId, String decisionDigest, SlotBinding slot1, SlotBinding slot2,
            FrozenPhaseDescriptor descriptor, FrozenPlanningInput frozen) {
        return persist(work, phase, rootId, source, speaker, registration, input, rootAvailable, consultationCallId, planningCallId,
                decisionDigest, slot1, slot2, descriptor, frozen, null);
    }
    private PhaseInput persist(WorkRef work, ModelPhase phase, String rootId, Source source, String speaker,
            ProfessionalRegistration registration, TeamRuntimeInputs.InputDocument input, long rootAvailable,
            String consultationCallId, String planningCallId, String decisionDigest, SlotBinding slot1, SlotBinding slot2,
            FrozenPhaseDescriptor descriptor, FrozenPlanningInput frozen, BoundCapture capture) {
        require(source.sourceMessageId() > 0 && source.messageCutoffSeq() > 0 && nonblank(speaker), "INVALID_SOURCE_MESSAGE");
        require(store.find(work, phase).isEmpty(), "INPUT_ALREADY_CAPTURED");
        require(input.turns().size() <= 100 && input.systemPrompt().length()
                + input.turns().stream().mapToLong(t -> t.text().length()).sum() <= 64_000, "INPUT_TOO_LARGE");
        validateDescriptor(descriptor, registration);
        var config = descriptor.configuration();
        FixedModelConfigurationDigest.requireValid(config);
        require(!"default".equalsIgnoreCase(config.model()) && config.chatCompletionsPath().endsWith("/chat/completions")
                && catalog.credentialAvailable(config.credential()), "FIXED_CONFIGURATION_UNAVAILABLE");
        boolean strict = descriptor.budgetMode() == TeamBudgetMode.STRICT;
        Long tokens = null;
        if (strict) {
            var counter = catalog.counter(config, descriptor.tokenCounterId()).orElseThrow(() -> failure("TOKEN_COUNTER_UNAVAILABLE"));
            require(nonblank(counter.id()) && catalog.counter(config, counter.id()).isPresent(), "TOKEN_COUNTER_UNAVAILABLE");
            tokens = counter.upperBound(config, input.systemPrompt(), input.turns());
            require(tokens > 0 && tokens <= limits.maxInputTokens() && Math.addExact(tokens, config.maxOutputTokens()) <= rootAvailable, "BUDGET_EXHAUSTED");
        }
        require(config.maxOutputTokens() <= limits.maxOutputTokens(), "BUDGET_EXHAUSTED");
        BoundEnvelope boundEnvelope = null;
        if (capture != null) boundEnvelope = new BoundEnvelope(2, input, frozen, capture.facts(), capture.filteredFactsJson(), capture.factsDigest(), capture.asCaptureRef());
        else if (rootId != null) {
            var rootWork = store.findRootWork(rootId, work.sessionId(), work.topicId()).orElseThrow(() -> failure("PLANNING_INPUT_NOT_FOUND"));
            var base = store.find(rootWork, ModelPhase.PLANNING).orElseThrow(() -> failure("PLANNING_INPUT_NOT_FOUND"));
            if (Integer.valueOf(3).equals(base.snapshot().inputSchemaVersion())) {
                var b = boundEnvelope(base); boundEnvelope = new BoundEnvelope(2, input, null, b.facts(), b.filteredFactsJson(), b.factsDigest(), b.captureRef());
            }
        }
        var draft = new RuntimeInputStore.InputSnapshot(UUID.randomUUID().toString(), work.sessionId(), work.topicId(), work.workItemId(),
                source.sourceMessageId(), source.messageCutoffSeq(), speaker, registration.identityId(), registration.templateRef(),
                registration.templateVersion(), 1, encode(config), boundEnvelope == null ? 2 : 3,
                boundEnvelope == null ? encode(new InputEnvelope(1, input, frozen)) : encode(boundEnvelope), "", config.configurationDigest(), descriptor.tokenCounterId(), tokens,
                strict ? limits.maxInputTokens() : null, (long) config.maxOutputTokens(), Math.min(config.overallTimeout().toMillis(), limits.rootTimeout().toMillis()),
                LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC), descriptor.budgetMode(), strict ? InputCountStatus.COUNTED : InputCountStatus.UNKNOWN);
        var metadata = new PhaseInput(phase, rootId, consultationCallId, planningCallId, decisionDigest, slot1, slot2, draft);
        var snapshot = new RuntimeInputStore.InputSnapshot(draft.id(), draft.sessionId(), draft.topicId(), draft.workItemId(),
                draft.sourceMessageId(), draft.messageCutoffSeq(), draft.speakerParticipantId(), draft.speakerAgentIdentityId(),
                draft.templateRef(), draft.templateVersion(), draft.configSchemaVersion(), draft.configJson(), draft.inputSchemaVersion(),
                draft.inputJson(), digest(metadata, draft), draft.configDigest(), draft.tokenCounter(), draft.inputTokenCount(),
                draft.maxInputTokens(), draft.maxOutputTokens(), draft.timeoutMillis(), draft.createdAt(), draft.budgetMode(), draft.inputCountStatus());
        var result = new PhaseInput(phase, rootId, consultationCallId, planningCallId, decisionDigest, slot1, slot2, snapshot);
        store.insert(result); return result;
    }
    private RuntimeTrustedCatalog.Template template(ProfessionalRegistration registration) {
        var t = catalog.template(registration.templateRef()).orElseThrow(() -> failure("TEMPLATE_UNAVAILABLE"));
        require(registration.templateRef().equals(t.ref()) && registration.templateVersion().equals(t.version())
                && nonblank(t.nonSensitiveSystemPrompt()), "TEMPLATE_UNAVAILABLE"); return t;
    }
    private FrozenPhaseDescriptor freeze(ProfessionalRegistration registration) {
        var t = template(registration);
        var config = catalog.configuration(registration.templateRef()).orElseThrow(() -> failure("FIXED_CONFIGURATION_UNAVAILABLE"));
        String counterId = limits.budgetMode() == TeamBudgetMode.STRICT ? catalog.counter(config).orElseThrow(() -> failure("TOKEN_COUNTER_UNAVAILABLE")).id() : null;
        var descriptor = new FrozenPhaseDescriptor(registration.identityId(), registration.templateRef(), registration.templateVersion(),
                safe(t.nonSensitiveSystemPrompt()), config, counterId, limits.budgetMode());
        validateDescriptor(descriptor, registration); return descriptor;
    }
    private void validateDescriptor(FrozenPhaseDescriptor d, ProfessionalRegistration r) {
        require(d != null && r.identityId().equals(d.identityId()) && r.templateRef().equals(d.templateRef())
                && r.templateVersion().equals(d.templateVersion()) && nonblank(d.templateText())
                && d.templateText().equals(safe(d.templateText())) && (d.budgetMode() == TeamBudgetMode.ACTUAL_USAGE ? d.tokenCounterId() == null : nonblank(d.tokenCounterId())), "FROZEN_DESCRIPTOR_MISMATCH");
        FixedModelConfigurationDigest.requireValid(d.configuration());
        require(catalog.credentialAvailable(d.configuration().credential())
                && (d.budgetMode() == TeamBudgetMode.ACTUAL_USAGE || catalog.counter(d.configuration(), d.tokenCounterId()).filter(c -> d.tokenCounterId().equals(c.id())).isPresent()),
                "FROZEN_DESCRIPTOR_UNAVAILABLE");
    }
    public TeamRuntimeInputs.InputDocument document(PhaseInput input) { return envelope(input).document(); }
    public TeamRuntimeInputs.InputDocument initialContext(PhaseInput input) { return frozen(input).i0(); }
    private InputEnvelope envelope(PhaseInput input) {
        if (Integer.valueOf(3).equals(input.snapshot().inputSchemaVersion())) {
            var bound = boundEnvelope(input); return new InputEnvelope(1, bound.document(), bound.planning());
        }
        var envelope = decode(input.snapshot().inputJson(), InputEnvelope.class);
        require(envelope.contextVersion() == 1 && envelope.document() != null, "INPUT_CONTEXT_VERSION_UNSUPPORTED");
        require(input.phase() == ModelPhase.PLANNING ? envelope.planning() != null : envelope.planning() == null,
                "INVALID_FROZEN_PLANNING_CONTEXT");
        return envelope;
    }
    public BoundEnvelope boundEnvelope(PhaseInput input) {
        require(Integer.valueOf(3).equals(input.snapshot().inputSchemaVersion()), "BOUND_INPUT_REQUIRED");
        var b = decode(input.snapshot().inputJson(), BoundEnvelope.class);
        require(b.contextVersion() == 2 && b.document() != null && b.facts() != null && b.facts().schemaVersion() == 1
                && BoundCapture.canonicalFactsJson(b.facts()).equals(b.filteredFactsJson())
                && BoundCapture.digestCanonicalFacts(b.filteredFactsJson()).equals(b.factsDigest())
                && new com.easyshell.server.ai.team.execution.TeamExecutionTypes.BoundReadCaptureRef(b.facts().schemaVersion(),
                    b.facts().captureId(), b.facts().profile(), b.facts().capabilityDigest(), b.factsDigest()).equals(b.captureRef())
                && (input.phase() == ModelPhase.PLANNING ? b.planning() != null : b.planning() == null), "BOUND_FACTS_MISMATCH");
        return b;
    }
    private FrozenPlanningInput frozen(PhaseInput input) {
        require(input.phase() == ModelPhase.PLANNING, "PLANNING_INPUT_MISMATCH");
        var frozen = envelope(input).planning();
        require(frozen.contextVersion() == 1 && frozen.i0() != null, "INPUT_CONTEXT_VERSION_UNSUPPORTED");
        validateDescriptor(frozen.planning(), ProfessionalRegistration.coordinator());
        validateDescriptor(frozen.resource(), ProfessionalRegistration.operations());
        validateDescriptor(frozen.safety(), ProfessionalRegistration.security());
        validateDescriptor(frozen.summary(), ProfessionalRegistration.coordinator());
        boolean boundInput = Integer.valueOf(3).equals(input.snapshot().inputSchemaVersion());
        require(frozen.i0().systemPrompt().equals(frozen.summary().templateText())
                && frozen.planning().templateText().equals(frozen.summary().templateText() + PLANNING_PROTOCOL)
                && frozen.planning().configuration().equals(frozen.summary().configuration())
                && Objects.equals(frozen.planning().tokenCounterId(), frozen.summary().tokenCounterId())
                && frozen.planning().budgetMode() == frozen.summary().budgetMode()
                && frozen.resource().budgetMode() == frozen.planning().budgetMode() && frozen.safety().budgetMode() == frozen.planning().budgetMode()
                && !frozen.i0().turns().isEmpty() && frozen.i0().turns().size() <= 100,
                "INVALID_FROZEN_PLANNING_CONTEXT");
        if (boundInput) {
            var b = boundEnvelope(input);
            require(frozen.i0().turns().size() == 1 && frozen.i0().turns().get(0).role() == TeamModelAdapter.Role.USER,
                    "BOUND_FACTS_MISMATCH");
            var payload = decode(frozen.i0().turns().get(0).text(), com.fasterxml.jackson.databind.JsonNode.class);
            require(payload.isObject() && payload.size() == 2 && payload.has("currentUserText")
                    && payload.has("facts"), "BOUND_I0_SHAPE_INVALID");
            require(payload.path("currentUserText").isTextual() && !payload.path("currentUserText").textValue().isBlank(),
                    "BOUND_I0_TEXT_INVALID");
            require(payload.path("currentUserText").textValue().equals(safe(payload.path("currentUserText").textValue())),
                    "BOUND_I0_TEXT_UNSANITIZED");
            require(payload.path("facts").isObject()
                    && canonicalTree(payload.path("facts")).equals(BoundCapture.canonicalFactsJson(b.facts())),
                    "BOUND_I0_FACTS_MISMATCH");
        } else {
            require(frozen.i0().turns().stream().allMatch(t -> t.text().equals(safe(t.text()))),
                    "INVALID_FROZEN_PLANNING_CONTEXT");
        }
        return frozen;
    }
    private String rootWorkId(PhaseInput input) {
        var document = envelope(input).document();
        require(document.turns().size() == 1, "INVALID_EXPERT_CONTEXT");
        var context = decode(document.turns().get(0).text(), ExpertContext.class);
        require(context.schemaVersion() == 1 && input.rootInputId().equals(context.rootInputId()), "INVALID_EXPERT_CONTEXT");
        // rootInputId is an opaque snapshot id, not a work id. Resolve by the planning Call's root
        // through the immutable child reference supplied in phase metadata storage.
        return store.findRootWork(input.rootInputId(), input.snapshot().sessionId(), input.snapshot().topicId())
                .orElseThrow(() -> failure("PLANNING_INPUT_NOT_FOUND")).workItemId();
    }
    private void writable() {
        policy.requireEnabled(); require(TransactionSynchronizationManager.isActualTransactionActive()
                && !TransactionSynchronizationManager.isCurrentTransactionReadOnly(), "RUNTIME_WRITE_TRANSACTION_REQUIRED");
    }
    private static ProfessionalRegistration registration(Expert expert) {
        require(expert != null, "EXPERT_IDENTITY_MISMATCH");
        return expert == Expert.OPERATIONS ? ProfessionalRegistration.operations() : ProfessionalRegistration.security();
    }
    private String question(String value) { require(nonblank(value) && value.length() <= 4000, "EXPERT_QUESTION_INVALID"); return safe(value); }
    private String answer(String value) { require(nonblank(value) && value.length() <= 16_000, "EXPERT_REPLY_INVALID"); return safe(value); }
    private String safe(String value) { require(value != null, "INVALID_INPUT"); return filter.filter(value); }
    private static boolean nonblank(String value) { return value != null && !value.isBlank(); }
    private static void sameSessionTopic(WorkRef a, WorkRef b) {
        require(a.sessionId().equals(b.sessionId()) && a.topicId().equals(b.topicId()), "RELATION_MISMATCH");
    }
    private String digest(PhaseInput metadata, RuntimeInputStore.InputSnapshot s) {
        String canonical = (s.budgetMode() == TeamBudgetMode.STRICT ? "" : s.budgetMode() + ":" + s.inputCountStatus() + ":") + encode(Arrays.asList("team-consult-input-v1", metadata.phase(), metadata.rootInputId(),
                metadata.consultationCallId(), metadata.sourcePlanningCallId(), metadata.sourceDecisionDigest(), metadata.slot1(), metadata.slot2(),
                s.id(), s.sessionId(), s.topicId(), s.workItemId(),
                s.sourceMessageId(), s.messageCutoffSeq(), s.speakerParticipantId(), s.speakerAgentIdentityId(), s.templateRef(),
                s.templateVersion(), s.configSchemaVersion(), s.configDigest(), s.inputSchemaVersion(), s.inputJson(), s.tokenCounter(),
                s.inputTokenCount(), s.maxInputTokens(), s.maxOutputTokens(), s.timeoutMillis()));
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    private static SlotBinding binding(Slot slot) {
        return new SlotBinding(slot.child().workItemId(), slot.consultationCallId(), slot.reply() == null ? null : slot.reply().callId(),
                slot.reply() == null ? null : Long.valueOf(slot.reply().messageId()), slot.missingReason());
    }
    private static void evidence(Slot slot, com.easyshell.server.ai.team.execution.TeamConsultationContract.ExpertEvidence evidence) {
        require(evidence != null && evidence.slot().childSlot() == (slot.expert() == Expert.OPERATIONS ? 1 : 2)
                && slot.consultationCallId().equals(evidence.consultationCallId())
                && Objects.equals(slot.reply() == null ? null : slot.reply().messageId(), evidence.replyMessageId())
                && slot.missingReason() == evidence.missingReason(), "EXPERT_EVIDENCE_MISMATCH");
    }
    private static void planningSource(WorkRef root, com.easyshell.server.ai.team.execution.TeamConsultationContract.StageSource source,
            com.easyshell.server.ai.team.execution.TeamExecutionTypes.CallRef planningCall, String digest) {
        require(source != null && source.phase() == ModelPhase.PLANNING && source.sourcePlanningCallId() == null
                && source.sourceDecisionDigest() == null && planningCall != null && root.equals(planningCall.run().work())
                && nonblank(digest), "PLANNING_INPUT_MISMATCH");
    }
    private String encode(Object value) {
        try { return json.writeValueAsString(value); } catch (Exception invalid) { throw failure("INVALID_SNAPSHOT_ENCODING"); }
    }
    private String canonicalTree(com.fasterxml.jackson.databind.JsonNode value) {
        try { return BoundCapture.canonicalFactsJson(json.treeToValue(value, FrozenBoundFacts.class)); }
        catch (Exception invalid) { throw failure("BOUND_FACTS_MISMATCH"); }
    }
    private <T> T decode(String value, Class<T> type) {
        try { return json.readValue(value, type); } catch (Exception invalid) { throw failure("INVALID_SNAPSHOT_ENCODING"); }
    }
}
