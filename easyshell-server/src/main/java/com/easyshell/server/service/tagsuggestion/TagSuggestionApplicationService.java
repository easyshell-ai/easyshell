package com.easyshell.server.service.tagsuggestion;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.service.HostTagMemberships;
import com.easyshell.server.service.HostTagMemberships.NamedAttachment;
import com.easyshell.server.service.tagsuggestion.TagSuggestionApplication.Confirmation;
import com.easyshell.server.service.tagsuggestion.TagSuggestionApplication.Counts;
import com.easyshell.server.service.tagsuggestion.TagSuggestionApplication.Item;
import com.easyshell.server.service.tagsuggestion.TagSuggestionApplication.Reason;
import com.easyshell.server.service.tagsuggestion.TagSuggestionApplication.Retry;
import com.easyshell.server.service.tagsuggestion.TagSuggestionApplication.Selection;
import com.easyshell.server.service.tagsuggestion.TagSuggestionApplication.Status;
import com.easyshell.server.service.tagsuggestion.TagSuggestionApplicationStore.Receipt;
import com.easyshell.server.service.tagsuggestion.TagSuggestionApplicationStore.Target;
import com.easyshell.server.service.tagsuggestion.TagSuggestionApplicationStore.Work;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.text.Normalizer;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;

@Service
@Slf4j
public class TagSuggestionApplicationService {
    private static final int MAX_CANDIDATES = 8;
    private static final int MAX_HOSTS_PER_CANDIDATE = 20;
    private static final int MAX_TAG_NAME = 64;
    private static final Duration RECEIPT_TTL = Duration.ofDays(7);
    private static final String TAG_COLOR = "#1890ff";

    private final TagSuggestionProposalStore proposals;
    private final TagSuggestionApplicationStore store;
    private final HostTagMemberships memberships;
    private final HostAclService acl;
    private final AuditLogService audit;
    private final ObjectMapper json;
    private final TransactionTemplate transaction;

    public TagSuggestionApplicationService(TagSuggestionProposalStore proposals, TagSuggestionApplicationStore store,
                                           HostTagMemberships memberships, HostAclService acl,
                                           AuditLogService audit, ObjectMapper json, PlatformTransactionManager manager) {
        this.proposals = proposals;
        this.store = store;
        this.memberships = memberships;
        this.acl = acl;
        this.audit = audit;
        this.json = json;
        this.transaction = new TransactionTemplate(manager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public TagSuggestionApplication confirm(String proposalId, Confirmation confirmation, ActiveUser actor, String ip) {
        if (!canonicalUuid(proposalId)) throw proposalNotFound();
        if (confirmation == null || !canonicalUuid(confirmation.applicationId())) throw invalidSelection();
        var selections = normalize(confirmation.selections());
        String applicationId = confirmation.applicationId();
        String digest = digest(selections);
        Receipt receipt = store.find(applicationId);
        if (receipt == null) receipt = reserve(proposalId, applicationId, selections, digest, actor.id());
        if (receipt.actorId() != actor.id()) throw accessDenied();
        if (!receipt.proposalId().equals(proposalId) || !receipt.digest().equals(digest)) {
            throw new BusinessException(409, "TAG_SUGGESTIONS_APPLICATION_CONFLICT",
                    "This confirmation ID is already bound to different selections");
        }
        requireUnexpired(receipt);
        for (Work work : store.work(applicationId)) {
            if (work.status() == Status.PENDING) execute(receipt, work, actor, ip);
        }
        return get(proposalId, applicationId, actor.id());
    }

    public TagSuggestionApplication get(String proposalId, String applicationId, long actorId) {
        var receipt = requireReceipt(proposalId, applicationId, actorId);
        var results = store.results(applicationId);
        var visible = acl.activeAgentIds(actorId);
        var counts = new EnumMap<Status, Integer>(Status.class);
        var items = new ArrayList<Item>(results.size());
        for (var result : results) {
            var target = result.target();
            boolean showHost = result.currentHost() && visible.contains(target.agentId());
            counts.merge(result.status(), 1, Integer::sum);
            items.add(new Item(target.id(), target.candidateId(), showHost ? target.agentId() : null,
                    showHost ? target.hostname() : null, result.tagId(), target.tagName(), result.status(),
                    result.reason(), result.retryable()));
        }
        requireUnexpired(receipt);
        return new TagSuggestionApplication(applicationId, proposalId, receipt.expiresAt(),
                new Counts(counts.getOrDefault(Status.PENDING, 0), counts.getOrDefault(Status.APPLIED, 0),
                        counts.getOrDefault(Status.ALREADY_PRESENT, 0), counts.getOrDefault(Status.FAILED, 0)),
                List.copyOf(items));
    }

    public TagSuggestionApplication retry(String proposalId, String applicationId, Retry request,
                                          ActiveUser actor, String ip) {
        var receipt = requireReceipt(proposalId, applicationId, actor.id());
        var itemIds = retryIds(request);
        var selected = store.work(applicationId).stream().filter(work -> itemIds.contains(work.id())).toList();
        if (selected.size() != itemIds.size()) throw invalidRetry();
        for (Work work : selected) {
            if (work.status() == Status.FAILED && work.retryable()) execute(receipt, work, actor, ip);
        }
        return get(proposalId, applicationId, actor.id());
    }

    private Receipt reserve(String proposalId, String applicationId, List<Selection> selections,
                            String digest, long actorId) {
        Receipt receipt;
        try {
            receipt = transaction.execute(status -> {
                Instant proposalExpiry = store.proposalExpiry(proposalId, actorId, true);
                var existing = store.find(applicationId);
                if (existing != null) return existing;
                Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
                requireActiveProposal(proposalExpiry, now);
                var proposal = proposals.find(proposalId, actorId);
                if (proposal == null) throw proposalNotFound();
                var created = new Receipt(applicationId, proposalId, actorId, digest, now.plus(RECEIPT_TTL));
                store.insert(created, targets(selections, proposal));
                return created;
            });
        } catch (DataAccessException failure) {
            if (!duplicateKey(failure)) throw failure;
            // An in-flight confirmation may have won the UUID insert. Re-read
            // after the losing transaction has rolled back, with a fresh view.
            var existing = store.find(applicationId);
            if (existing == null) throw failure;
            return existing;
        }
        try {
            transaction.executeWithoutResult(status -> store.pruneExpired(Instant.now()));
        } catch (DataAccessException | TransactionException failure) {
            log.warn("Unable to prune expired tag suggestion receipts", failure);
        }
        return receipt;
    }

    private void execute(Receipt receipt, Work work, ActiveUser actor, String ip) {
        try {
            try {
                applyItem(receipt, work, actor, ip);
            } catch (TagRace changed) {
                // A different host may have created the same name, or a tag
                // was edited between lookup and row lock. Start a fresh transaction.
                applyItem(receipt, work, actor, ip);
            }
        } catch (TagRace stillChanging) {
            recordFailure(receipt, work, Reason.TAG_SUGGESTIONS_BUSY);
        } catch (DataAccessException | TransactionException failure) {
            // Includes MySQL 1213, which has already aborted the entire item
            // transaction. Record failure only after rollback, in a new transaction.
            if (lockContention(failure)) {
                recordFailure(receipt, work, Reason.TAG_SUGGESTIONS_BUSY);
            } else {
                log.warn("Unable to write tag suggestion item {}", work.id(), failure);
                recordFailure(receipt, work, Reason.TAG_SUGGESTIONS_WRITE_FAILED);
            }
        }
    }

    private void applyItem(Receipt receipt, Work work, ActiveUser actor, String ip) {
        transaction.executeWithoutResult(status -> {
            Target target = lockTarget(receipt, work);
            if (target == null) return;
            Reason denied = checkAuthority(actor.id(), target);
            if (denied != null) {
                store.finish(work, Status.FAILED, null, denied);
                return;
            }
            var attachment = attach(target);
            if (attachment.isEmpty()) {
                store.finish(work, Status.FAILED, null, Reason.TAG_SUGGESTIONS_TAG_NAME_CONFLICT);
                return;
            }
            var tag = attachment.get();
            if (tag.added()) {
                audit.logSync(actor.id(), actor.username(), "ADD_AGENT_TAG", "tag", Long.toString(tag.tagId()),
                        target.agentId(), ip, "success");
            }
            store.finish(work, tag.added() ? Status.APPLIED : Status.ALREADY_PRESENT, tag.tagId(), null);
        });
    }

    private Optional<NamedAttachment> attach(Target target) {
        try {
            return memberships.addByExactName(target.agentId(), target.generation(), target.tagName(), TAG_COLOR);
        } catch (BusinessException failure) {
            if (failure.getCode() == 409 && failure.getErrorCode() == null) throw new TagRace(failure);
            throw failure;
        } catch (DataAccessException failure) {
            if (duplicateKey(failure)) throw new TagRace(failure);
            throw failure;
        }
    }

    private Reason checkAuthority(long actorId, Target target) {
        if (store.lockCurrentGeneration(target.agentId()) != target.generation()) {
            return Reason.TAG_SUGGESTIONS_HOST_CHANGED;
        }
        if (!store.lockActiveActor(actorId)) return Reason.TAG_SUGGESTIONS_ACCESS_DENIED;
        return store.lockAgentLifecycle(target.agentId());
    }

    private void recordFailure(Receipt receipt, Work work, Reason reason) {
        transaction.executeWithoutResult(status -> {
            if (lockTarget(receipt, work) != null) store.finish(work, Status.FAILED, null, reason);
        });
    }

    private Target lockTarget(Receipt receipt, Work work) {
        try {
            if (!store.lockUnexpiredReceipt(receipt.id(), Instant.now())) return null;
            return store.lockTarget(receipt.id(), work);
        } catch (DataAccessException failure) {
            // A concurrent replay owns the receipt/item. Its outcome is the
            // one to report; a pending item can still be resumed by confirmation.
            if (hasSqlCode(failure, 3572, 50200)) return null;
            throw failure;
        }
    }

    private Receipt requireReceipt(String proposalId, String applicationId, long actorId) {
        if (!canonicalUuid(proposalId)) throw proposalNotFound();
        if (!canonicalUuid(applicationId)) throw invalidSelection();
        var receipt = store.find(applicationId);
        if (receipt == null) {
            requireActiveProposal(store.proposalExpiry(proposalId, actorId, false), Instant.now());
            throw applicationNotFound();
        }
        if (receipt.actorId() != actorId) throw accessDenied();
        if (!receipt.proposalId().equals(proposalId)) throw proposalNotFound();
        requireUnexpired(receipt);
        return receipt;
    }

    private static void requireActiveProposal(Instant expiresAt, Instant now) {
        if (expiresAt == null) throw proposalNotFound();
        if (!expiresAt.isAfter(now)) {
            throw new BusinessException(410, "TAG_SUGGESTIONS_PROPOSAL_EXPIRED", "This tag proposal has expired");
        }
    }

    private static void requireUnexpired(Receipt receipt) {
        if (!receipt.expiresAt().isAfter(Instant.now())) {
            throw new BusinessException(410, "TAG_SUGGESTIONS_APPLICATION_EXPIRED", "This tag confirmation has expired");
        }
    }

    private static List<Selection> normalize(List<Selection> requested) {
        if (requested == null || requested.isEmpty() || requested.size() > MAX_CANDIDATES) throw invalidSelection();
        var selections = new TreeMap<String, Selection>();
        int totalItems = 0;
        for (var selection : requested) {
            if (selection == null || !canonicalUuid(selection.candidateId()) || selection.agentIds() == null
                    || selection.agentIds().isEmpty() || selection.agentIds().size() > MAX_HOSTS_PER_CANDIDATE) {
                throw invalidSelection();
            }
            totalItems += selection.agentIds().size();
            if (totalItems > TagSuggestionProposal.MAX_ITEMS) throw invalidSelection();
            var hosts = new TreeSet<String>();
            for (String id : selection.agentIds()) {
                if (id == null || id.isBlank() || id.length() > 64 || !hosts.add(id)) throw invalidSelection();
            }
            var normalized = new Selection(selection.candidateId(), canonicalName(selection.tagName()), List.copyOf(hosts));
            if (selections.putIfAbsent(normalized.candidateId(), normalized) != null) throw invalidSelection();
        }
        return List.copyOf(selections.values());
    }

    private static String canonicalName(String name) {
        if (name == null) throw invalidSelection();
        String canonical = Normalizer.normalize(name.strip(), Normalizer.Form.NFC);
        if (canonical.isBlank() || canonical.length() > MAX_TAG_NAME || name.codePoints().anyMatch(code ->
                Character.isISOControl(code) || Character.getType(code) == Character.SURROGATE)) {
            throw invalidSelection();
        }
        return canonical;
    }

    private static List<Target> targets(List<Selection> selections, TagSuggestionProposal proposal) {
        var targets = new ArrayList<Target>();
        for (var selection : selections) {
            var candidate = proposal.candidates().stream()
                    .filter(entry -> entry.candidateId().equals(selection.candidateId()))
                    .findFirst().orElseThrow(TagSuggestionApplicationService::invalidSelection);
            for (String agentId : selection.agentIds()) {
                var host = candidate.hosts().stream().filter(entry -> entry.agentId().equals(agentId))
                        .findFirst().orElseThrow(TagSuggestionApplicationService::invalidSelection);
                targets.add(new Target(UUID.randomUUID().toString(), selection.candidateId(), agentId,
                        host.generation(), host.hostname(), selection.tagName()));
            }
        }
        return targets;
    }

    private String digest(List<Selection> selections) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(selections)));
        } catch (NoSuchAlgorithmException | JsonProcessingException failure) {
            throw new IllegalStateException("Cannot fingerprint tag suggestion selections", failure);
        }
    }

    private static Set<String> retryIds(Retry request) {
        if (request == null || request.itemIds() == null || request.itemIds().isEmpty()
                || request.itemIds().size() > TagSuggestionProposal.MAX_ITEMS) {
            throw invalidRetry();
        }
        var ids = new HashSet<String>();
        for (String itemId : request.itemIds()) {
            if (!canonicalUuid(itemId) || !ids.add(itemId)) throw invalidRetry();
        }
        return ids;
    }

    private static boolean canonicalUuid(String id) {
        if (id == null || id.length() != 36) return false;
        try {
            return UUID.fromString(id).toString().equals(id);
        } catch (IllegalArgumentException malformed) {
            return false;
        }
    }

    private static boolean duplicateKey(Throwable failure) {
        return hasSqlCode(failure, 1062, 23505);
    }

    private static boolean lockContention(Throwable failure) {
        return hasSqlCode(failure, 3572, 50200, 1213, 1205, 40001);
    }

    private static boolean hasSqlCode(Throwable failure, int... codes) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql) {
                for (SQLException error = sql; error != null; error = error.getNextException()) {
                    for (int code : codes) {
                        if (code == error.getErrorCode()) return true;
                    }
                }
            }
        }
        return false;
    }

    private static BusinessException invalidSelection() {
        return new BusinessException(400, "TAG_SUGGESTIONS_INVALID_SELECTION",
                "Choose valid names and hosts from this tag proposal within the confirmation limit");
    }

    private static BusinessException invalidRetry() {
        return new BusinessException(400, "TAG_SUGGESTIONS_INVALID_RETRY",
                "Choose valid items from this tag confirmation");
    }

    private static BusinessException proposalNotFound() {
        return new BusinessException(404, "TAG_SUGGESTIONS_PROPOSAL_NOT_FOUND", "Tag proposal not found");
    }

    private static BusinessException applicationNotFound() {
        return new BusinessException(404, "TAG_SUGGESTIONS_APPLICATION_NOT_FOUND", "Tag confirmation not found");
    }

    private static BusinessException accessDenied() {
        return new BusinessException(403, "TAG_SUGGESTIONS_ACCESS_DENIED", "Access denied to this tag confirmation");
    }

    private static final class TagRace extends RuntimeException {
        TagRace(Throwable cause) {
            super(cause);
        }
    }
}
