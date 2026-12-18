package com.easyshell.server.service.tagsuggestion;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.service.tagsuggestion.TagSuggestionProposal.Candidate;
import com.easyshell.server.service.tagsuggestion.TagSuggestionProposal.Evidence;
import com.easyshell.server.service.tagsuggestion.TagSuggestionProposal.Host;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Service
public class TagSuggestionProposalService {
    public static final int MAX_HOSTS = 20;
    private static final Duration PROPOSAL_LIFETIME = Duration.ofMinutes(15);
    private static final Set<Integer> CONTENTION_CODES = Set.of(3572, 50200, 1213, 1205, 40001);
    private final TagSuggestionProposalInventory inventory;
    private final TagSuggestionProposalModel model;
    private final TagSuggestionProposalStore store;
    private final TransactionTemplate transaction;

    TagSuggestionProposalService(TagSuggestionProposalInventory inventory, TagSuggestionProposalModel model,
                                 TagSuggestionProposalStore store, PlatformTransactionManager manager) {
        this.inventory = inventory;
        this.model = model;
        this.store = store;
        this.transaction = new TransactionTemplate(manager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public TagSuggestionProposal generate(long actorId, List<String> agentIds) {
        if (agentIds == null || agentIds.isEmpty() || agentIds.size() > MAX_HOSTS
                || agentIds.stream().anyMatch(id -> id == null || id.isBlank() || id.length() > 64)
                || new HashSet<>(agentIds).size() != agentIds.size()) {
            throw new BusinessException(400, "Select between 1 and 20 unique host IDs");
        }

        var selected = inventory.authorizedHosts(actorId, agentIds);
        model.requireEnabled();
        Map<String, String> idsByRef = new LinkedHashMap<>();
        Map<String, Map<String, Evidence>> proofsByHostRef = new LinkedHashMap<>();
        String requestRef = uuid().replace("-", "").substring(0, 12);
        inventory.evidence(selected).forEach((id, proofs) -> {
            String hostRef = "h" + (idsByRef.size() + 1) + "-" + requestRef;
            idsByRef.put(hostRef, id);
            Map<String, Evidence> byRef = new LinkedHashMap<>();
            proofs.forEach(proof -> byRef.put(hostRef + "-e" + (byRef.size() + 1), proof));
            proofsByHostRef.put(hostRef, byRef);
        });

        // There is no database transaction or row lock across the outbound call.
        var response = model.call(proofsByHostRef, () -> inventory.requireUnchanged(actorId, selected));
        var suggestions = model.parse(response, proofsByHostRef);
        var existing = inventory.existingTags(suggestions.stream().map(TagSuggestionProposalModel.Suggestion::name).toList());
        List<Candidate> candidates = suggestions.stream().map(candidate -> {
            List<Host> hosts = candidate.hosts().stream().map(host -> {
                String id = idsByRef.get(host.hostRef());
                var identity = selected.get(id);
                return new Host(id, identity.hostname(), identity.generation(), host.evidence());
            }).toList();
            return new Candidate(uuid(), candidate.name(), existing.get(candidate.name()), hosts);
        }).toList();

        Instant expiresAt = Instant.now().plus(PROPOSAL_LIFETIME).truncatedTo(ChronoUnit.MICROS);
        var proposal = new TagSuggestionProposal(uuid(), expiresAt, candidates);
        try {
            transaction.executeWithoutResult(status -> {
                inventory.lockUnchanged(actorId, selected);
                store.insert(actorId, proposal);
            });
        } catch (DataAccessException failure) {
            if (!lockContention(failure)) throw failure;
            throw new BusinessException(409, "TAG_SUGGESTIONS_BUSY", "Selected hosts are busy; try again");
        }
        return proposal;
    }

    private static boolean lockContention(DataAccessException failure) {
        if (failure instanceof PessimisticLockingFailureException) return true;
        for (Throwable cause = failure.getCause(); cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql && CONTENTION_CODES.contains(sql.getErrorCode())) return true;
        }
        return false;
    }

    private static String uuid() {
        return UUID.randomUUID().toString();
    }
}
