package com.easyshell.server.service.tagsuggestion;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.Tag;
import com.easyshell.server.repository.TagRepository;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.tagsuggestion.TagSuggestionApplication.Confirmation;
import com.easyshell.server.service.tagsuggestion.TagSuggestionApplication.Item;
import com.easyshell.server.service.tagsuggestion.TagSuggestionApplication.Reason;
import com.easyshell.server.service.tagsuggestion.TagSuggestionApplication.Retry;
import com.easyshell.server.service.tagsuggestion.TagSuggestionApplication.Selection;
import com.easyshell.server.service.tagsuggestion.TagSuggestionApplication.Status;
import com.easyshell.server.service.tagsuggestion.TagSuggestionProposal.Candidate;
import com.easyshell.server.service.tagsuggestion.TagSuggestionProposal.Host;
import com.easyshell.server.support.TemplateH2Database;
import com.easyshell.server.websocket.AgentWebSocketHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "easyshell.host-facts.sweep-delay-ms=600000",
        "easyshell.cluster-rules.worker-delay-ms=600000",
        "spring.datasource.hikari.connection-init-sql=SET LOCK_TIMEOUT 20000",
        "spring.jpa.hibernate.ddl-auto=none"
})
@ActiveProfiles("test")
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class TagSuggestionApplicationTest {
    private static final String PATH = "/api/v1/hosts/tag-suggestions/{proposalId}/applications";
    private static final ActiveUser ACTOR = new ActiveUser(8420L, "tag-suggestions-user");
    private static final ActiveUser OTHER_ACTOR = new ActiveUser(8421L, "tag-suggestions-other");
    private static final String IP = "192.0.2.10";

    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactions;
    @Autowired TagSuggestionProposalStore proposals;
    @Autowired TagSuggestionApplicationService applications;
    @Autowired ObjectMapper json;
    @Autowired MockMvc mvc;
    @MockitoBean AgentWebSocketHandler socket;
    @MockitoBean StringRedisTemplate redis;
    @MockitoSpyBean AuditLogService audit;
    @MockitoSpyBean TagRepository tags;

    private String prefix;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        String url = TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        registry.add("spring.datasource.url", () -> url);
    }

    @BeforeEach
    void seedUsers() {
        prefix = "suggest-" + uuid().substring(0, 8) + "-";
        jdbc.update("UPDATE lite_setup_state SET initialized=1 WHERE id=1");
        addUser(ACTOR);
        addUser(OTHER_ACTOR);
    }

    @Test
    void confirmationReusesTagsAndLostResponseCanBeRecoveredAfterProposalExpiry() throws Exception {
        var first = host("first");
        var second = host("second");
        var proposal = proposal(ACTOR, Instant.now().plusSeconds(120), candidate(first, second));
        String candidate = proposal.candidates().get(0).candidateId();
        Long manualTag = insertManualTag("Café");
        jdbc.update("INSERT INTO agent_tag(tag_id,agent_id) VALUES(?,?)", manualTag, first.agentId());
        var request = new Confirmation(uuid(), List.of(selection(candidate, "  Cafe\u0301 ", second, first)));

        mvc.perform(get(PATH + "/{app}", proposal.proposalId(), request.applicationId()).with(authentication(auth(ACTOR))))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("TAG_SUGGESTIONS_APPLICATION_NOT_FOUND"));
        mvc.perform(get(PATH + "/{app}", proposal.proposalId(), request.applicationId()).with(authentication(auth(OTHER_ACTOR))))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("TAG_SUGGESTIONS_PROPOSAL_NOT_FOUND"));
        mvc.perform(post(PATH, proposal.proposalId()).with(authentication(auth(ACTOR)))
                        .contentType("application/json").content(json.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.counts.applied").value(1))
                .andExpect(jsonPath("$.data.counts.alreadyPresent").value(1))
                .andExpect(jsonPath("$.data.items[0].tagName").value("Café"))
                .andExpect(jsonPath("$.data.items[0].tagId").value(manualTag));

        mvc.perform(get(PATH + "/{app}", proposal.proposalId(), request.applicationId()).with(authentication(auth(OTHER_ACTOR))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("TAG_SUGGESTIONS_ACCESS_DENIED"));
        jdbc.update("UPDATE host_tag_suggestion_proposal SET expires_at=? WHERE id=?",
                LocalDateTime.now(ZoneOffset.UTC).minusSeconds(5), proposal.proposalId());
        mvc.perform(get(PATH + "/{app}", proposal.proposalId(), uuid()).with(authentication(auth(ACTOR))))
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.errorCode").value("TAG_SUGGESTIONS_PROPOSAL_EXPIRED"));
        assertCode("TAG_SUGGESTIONS_PROPOSAL_EXPIRED",
                () -> apply(proposal, new Confirmation(uuid(), request.selections()), ACTOR));
        var repeated = apply(proposal,
                new Confirmation(request.applicationId(), List.of(selection(candidate, "Café", first, second))), ACTOR);
        assertThat(repeated.counts()).isEqualTo(new TagSuggestionApplication.Counts(0, 1, 1, 0));
        assertThat(repeated.items()).extracting(Item::tagId).containsOnly(manualTag);
        assertThat(jdbc.queryForObject("SELECT color FROM tag WHERE id=?", String.class, manualTag)).isEqualTo("#123456");
        assertThat(auditsFor(first)).isZero();
        assertThat(jdbc.queryForList("SELECT resource_id FROM audit_log WHERE action='ADD_AGENT_TAG' AND detail=?",
                String.class, second.agentId())).containsExactly(manualTag.toString());
        assertCode("TAG_SUGGESTIONS_APPLICATION_CONFLICT", () -> apply(proposal,
                new Confirmation(request.applicationId(), List.of(selection(candidate, "Changed", first, second))), ACTOR));
        assertCode("TAG_SUGGESTIONS_APPLICATION_CONFLICT", () -> apply(proposal,
                new Confirmation(request.applicationId(), List.of(selection(candidate, "Café", first))), ACTOR));
    }

    @Test
    void validatesTheEntireConfirmationAndIndependentItemBudgetBeforeAnyWrite() {
        var host = host("chosen");
        var other = host("outside");
        var candidate = candidate(host);
        var proposal = proposal(ACTOR, Instant.now().plusSeconds(120), candidate, candidate(other));
        var invalid = new Confirmation(uuid(), List.of(selection(candidate.candidateId(), prefix + "good", host),
                selection(proposal.candidates().get(1).candidateId(), prefix + "wrong", host)));
        assertCode("TAG_SUGGESTIONS_INVALID_SELECTION", () -> apply(proposal, invalid, ACTOR));
        assertThat(receipts(invalid.applicationId())).isZero();
        assertThat(auditsFor(host)).isZero();

        var hosts = IntStream.range(0, 20).mapToObj(index -> new Host("budget-" + index, "budget", 1, List.of()))
                .toArray(Host[]::new);
        var candidates = IntStream.range(0, 5).mapToObj(index -> candidate(hosts)).toArray(Candidate[]::new);
        var expanded = proposal(ACTOR, Instant.now().plusSeconds(120), candidates);
        var overBudget = new Confirmation(uuid(), expanded.candidates().stream()
                .map(entry -> selection(entry.candidateId(), prefix + "budget", hosts)).toList());
        assertCode("TAG_SUGGESTIONS_INVALID_SELECTION", () -> apply(expanded, overBudget, ACTOR));
        assertThat(receipts(overBudget.applicationId())).isZero();
        var invalidNames = List.of("x".repeat(65), "  ", "line\nbreak");
        for (String name : invalidNames) {
            var badName = new Confirmation(uuid(), List.of(selection(candidate.candidateId(), name, host)));
            assertCode("TAG_SUGGESTIONS_INVALID_SELECTION", () -> apply(proposal, badName, ACTOR));
            assertThat(receipts(badName.applicationId())).isZero();
        }
    }

    @Test
    void pendingInstallationCannotReceiveTagsAndLegacyRegistrationEvidenceStillCounts() {
        var pending = host("a-pending-install");
        var heartbeat = host("b-legacy-heartbeat");
        var version = host("c-legacy-version");
        jdbc.update("UPDATE agent SET registered_at=NULL WHERE id IN (?,?,?)",
                pending.agentId(), heartbeat.agentId(), version.agentId());
        jdbc.update("UPDATE agent SET last_heartbeat=CURRENT_TIMESTAMP WHERE id=?", heartbeat.agentId());
        jdbc.update("UPDATE agent SET agent_version='1.0' WHERE id=?", version.agentId());
        var candidate = candidate(pending, heartbeat, version);
        var proposal = proposal(ACTOR, Instant.now().plusSeconds(120), candidate);
        var request = new Confirmation(uuid(),
                List.of(selection(candidate.candidateId(), prefix + "registered", pending, heartbeat, version)));

        var receipt = apply(proposal, request, ACTOR);
        var denied = receipt.items().get(0);
        assertThat(denied.reason()).isEqualTo(Reason.TAG_SUGGESTIONS_HOST_CHANGED);
        assertThat(denied.retryable()).isFalse();
        assertThat(denied.agentId()).isNull();
        assertThat(denied.hostname()).isNull();
        assertThat(receipt.items().subList(1, 3)).extracting(Item::agentId)
                .containsExactly(heartbeat.agentId(), version.agentId());
        assertThat(receipt.counts().applied()).isEqualTo(2);
        assertThat(jdbc.queryForList("SELECT tag_id FROM agent_tag WHERE agent_id=?", Long.class, pending.agentId())).isEmpty();
        assertThat(auditsFor(pending)).isZero();

        jdbc.update("UPDATE agent SET last_heartbeat=NULL WHERE id=?", heartbeat.agentId());
        var after = applications.get(proposal.proposalId(), receipt.applicationId(), ACTOR.id());
        assertThat(after.items().get(1).status()).isEqualTo(Status.APPLIED);
        assertThat(after.items().get(1).agentId()).isNull();
        assertThat(after.items().get(1).hostname()).isNull();
    }

    @Test
    void verifiesTheConfirmedNameAgainstTheLockedTagRow() {
        var host = host("known-name-conflict");
        String expectedName = prefix + "Cafe";
        String actualName = prefix + "Café";
        long tagId = insertManualTag(actualName);
        var observed = new Tag();
        observed.setId(tagId);
        observed.setName(expectedName);
        doReturn(Optional.of(observed)).when(tags).findByName(expectedName);
        var candidate = candidate(host);
        var proposal = proposal(ACTOR, Instant.now().plusSeconds(120), candidate);
        var request = new Confirmation(uuid(), List.of(selection(candidate.candidateId(), expectedName, host)));

        assertNameConflict(apply(proposal, request, ACTOR), host, expectedName);
        assertThat(jdbc.queryForObject("SELECT color FROM tag WHERE id=?", String.class, tagId)).isEqualTo("#123456");
    }

    @Test
    void rechecksTheLockedNameAfterACollationCollisionOnConcurrentInsert() {
        var host = host("late-name-conflict");
        String expectedName = prefix + "Cafe";
        String actualName = prefix + "Café";
        var winner = new TransactionTemplate(transactions);
        winner.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        // H2 does not use MySQL's collation: simulate its lookup and duplicate-key verdict,
        // while a separate transaction actually commits the winning tag and the lock reads it.
        doAnswer(call -> {
            winner.executeWithoutResult(status -> insertManualTag(actualName));
            return Optional.empty();
        }).doAnswer(call -> tags.findByName(actualName)).when(tags).findByName(expectedName);
        doThrow(new DataIntegrityViolationException("equivalent name won the unique key",
                new SQLException("duplicate key", "23000", 1062)))
                .when(tags).save(argThat(tag -> expectedName.equals(tag.getName())));
        var candidate = candidate(host);
        var proposal = proposal(ACTOR, Instant.now().plusSeconds(120), candidate);
        var request = new Confirmation(uuid(), List.of(selection(candidate.candidateId(), expectedName, host)));

        var receipt = apply(proposal, request, ACTOR);
        assertNameConflict(receipt, host, expectedName);
        assertThat(retry(proposal, receipt, receipt.items().get(0).itemId())).isEqualTo(receipt);
        assertThat(jdbc.queryForList("SELECT name FROM tag WHERE name IN (?,?)", String.class, expectedName, actualName))
                .containsExactly(actualName);
    }

    @Test
    void holdsBusyIdentityWhileHealthyItemCommitsAndRetriesOnlySelectedFailures() throws Exception {
        var busy = host("a-busy");
        var healthy = host("b-healthy");
        var rotated = host("c-rotated");
        var deleting = host("d-deleting");
        var unselected = host("unselected");
        var candidate = candidate(busy, healthy, rotated, deleting, unselected);
        var proposal = proposal(ACTOR, Instant.now().plusSeconds(120), candidate);
        jdbc.update("UPDATE host_identity SET generation=2 WHERE agent_id=?", rotated.agentId());
        jdbc.update("UPDATE agent SET lifecycle_state='DELETING' WHERE id=?", deleting.agentId());
        var confirmation = new Confirmation(uuid(),
                List.of(selection(candidate.candidateId(), prefix + "mixed", busy, healthy, rotated, deleting)));

        var held = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var workers = Executors.newFixedThreadPool(2);
        try {
            var blocker = workers.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
                jdbc.queryForList("SELECT agent_id FROM host_identity WHERE agent_id=? FOR UPDATE", busy.agentId());
                held.countDown();
                await(release);
            }));
            TagSuggestionApplication initial;
            try {
                await(held);
                initial = workers.submit(() -> apply(proposal, confirmation, ACTOR)).get(5, TimeUnit.SECONDS);
                assertThat(auditsFor(healthy)).isOne();
            } finally {
                release.countDown();
            }
            blocker.get(5, TimeUnit.SECONDS);
            assertThat(initial.counts()).isEqualTo(new TagSuggestionApplication.Counts(0, 1, 0, 3));
            assertThat(initial.items()).extracting(Item::reason).containsExactly(
                    Reason.TAG_SUGGESTIONS_BUSY, null, Reason.TAG_SUGGESTIONS_HOST_CHANGED, Reason.TAG_SUGGESTIONS_HOST_DELETING);
            assertThat(initial.items().get(2).agentId()).isNull();
            assertThat(initial.items().get(3).hostname()).isNull();
            assertThat(apply(proposal, confirmation, ACTOR)).isEqualTo(initial);
            var busyItem = initial.items().get(0);
            assertCode("TAG_SUGGESTIONS_INVALID_RETRY", () -> retry(proposal, initial, busyItem.itemId(), uuid()));
            assertThat(auditsFor(busy)).isZero();
            jdbc.update("DELETE FROM host_tag_suggestion_proposal WHERE id=?", proposal.proposalId());

            var retried = retry(proposal, initial, busyItem.itemId(), initial.items().get(2).itemId());
            assertThat(retried.counts()).isEqualTo(new TagSuggestionApplication.Counts(0, 2, 0, 2));
            mvc.perform(post(PATH + "/{app}/retry", proposal.proposalId(), initial.applicationId())
                            .with(authentication(auth(ACTOR))).contentType("application/json")
                            .content(json.writeValueAsString(new Retry(List.of(busyItem.itemId())))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.counts.applied").value(2));
            mvc.perform(post(PATH + "/{app}/retry", proposal.proposalId(), initial.applicationId())
                            .with(authentication(auth(ACTOR))).contentType("application/json").content("{invalid"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.errorCode").value("TAG_SUGGESTIONS_INVALID_RETRY"));
            assertThat(auditsFor(busy)).isOne();
            assertThat(auditsFor(healthy)).isOne();
            assertThat(auditsFor(rotated)).isZero();
            assertThat(auditsFor(deleting)).isZero();
            assertThat(auditsFor(unselected)).isZero();
            Long tagId = retried.items().get(0).tagId();
            assertThat(jdbc.queryForList("SELECT agent_id FROM agent_tag WHERE tag_id=? ORDER BY agent_id", String.class, tagId))
                    .containsExactly(busy.agentId(), healthy.agentId());
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    void wholeTransactionDeadlockLeavesNoTagOrRelationAndCanBeRetried() {
        var host = host("deadlock");
        var candidate = candidate(host);
        var proposal = proposal(ACTOR, Instant.now().plusSeconds(120), candidate);
        String name = prefix + "rollback";
        var request = new Confirmation(uuid(), List.of(selection(candidate.candidateId(), name, host)));
        doThrow(new CannotAcquireLockException("transaction rolled back", new SQLException("deadlock", "40001", 1213)))
                .doCallRealMethod().when(audit).logSync(eq(ACTOR.id()), any(), eq("ADD_AGENT_TAG"), any(), any(),
                        eq(host.agentId()), any(), any());
        var failed = apply(proposal, request, ACTOR);
        assertThat(failed.items().get(0).reason()).isEqualTo(Reason.TAG_SUGGESTIONS_BUSY);
        assertThat(jdbc.queryForList("SELECT id FROM tag WHERE name=?", Long.class, name)).isEmpty();
        assertThat(jdbc.queryForList("SELECT tag_id FROM agent_tag WHERE agent_id=?", Long.class, host.agentId())).isEmpty();
        assertThat(auditsFor(host)).isZero();
        assertThat(retry(proposal, failed, failed.items().get(0).itemId()).items().get(0).status()).isEqualTo(Status.APPLIED);
        assertThat(auditsFor(host)).isOne();
    }

    @Test
    void pendingReceiptSurvivesAnInterruptedWriteAndOnlyOriginalConfirmationCanResume() throws Exception {
        var host = host("resume");
        var candidate = candidate(host);
        var proposal = proposal(ACTOR, Instant.now().plusSeconds(120), candidate);
        var request = new Confirmation(uuid(), List.of(selection(candidate.candidateId(), prefix + "resume", host)));
        doThrow(new IllegalStateException("interrupted before commit")).doCallRealMethod().when(audit)
                .logSync(eq(ACTOR.id()), any(), eq("ADD_AGENT_TAG"), any(), any(), eq(host.agentId()), any(), any());
        assertThatThrownBy(() -> apply(proposal, request, ACTOR)).hasMessage("interrupted before commit");
        var pending = applications.get(proposal.proposalId(), request.applicationId(), ACTOR.id());
        assertThat(pending.counts().pending()).isOne();
        String item = pending.items().get(0).itemId();
        assertThat(retry(proposal, pending, item)).isEqualTo(pending);
        jdbc.update("DELETE FROM host_tag_suggestion_proposal WHERE id=?", proposal.proposalId());
        var saved = apply(proposal, request, ACTOR);
        assertThat(saved.items().get(0).itemId()).isEqualTo(item);
        assertThat(saved.counts().applied()).isOne();
        assertThat(auditsFor(host)).isOne();
        mvc.perform(get(PATH + "/{app}", proposal.proposalId(), request.applicationId()).with(authentication(auth(ACTOR))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].status").value("APPLIED"));

        jdbc.update("UPDATE host_identity SET active=FALSE WHERE agent_id=?", host.agentId());
        mvc.perform(get(PATH + "/{app}", proposal.proposalId(), request.applicationId()).with(authentication(auth(ACTOR))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].agentId").doesNotExist())
                .andExpect(jsonPath("$.data.items[0].hostname").doesNotExist());
    }

    @Test
    void concurrentReplaysAndSameNameInAnotherReceiptProduceOneRelationPerHost() throws Exception {
        var first = host("first");
        var second = host("second");
        var candidate = candidate(first);
        var secondCandidate = candidate(second);
        var proposal = proposal(ACTOR, Instant.now().plusSeconds(120), candidate);
        var secondProposal = proposal(OTHER_ACTOR, Instant.now().plusSeconds(120), secondCandidate);
        String name = prefix + "parallel";
        var request = new Confirmation(uuid(), List.of(selection(candidate.candidateId(), name, first)));
        var secondRequest = new Confirmation(uuid(), List.of(selection(secondCandidate.candidateId(), name, second)));
        var start = new CountDownLatch(1);
        var workers = Executors.newFixedThreadPool(3);
        try {
            var a = workers.submit(() -> { await(start); return apply(proposal, request, ACTOR); });
            var b = workers.submit(() -> { await(start); return apply(proposal, request, ACTOR); });
            var c = workers.submit(() -> { await(start); return apply(secondProposal, secondRequest, OTHER_ACTOR); });
            start.countDown();
            a.get(10, TimeUnit.SECONDS);
            b.get(10, TimeUnit.SECONDS);
            c.get(10, TimeUnit.SECONDS);
        } finally {
            workers.shutdownNow();
        }
        var firstResult = applications.get(proposal.proposalId(), request.applicationId(), ACTOR.id());
        var secondResult = applications.get(secondProposal.proposalId(), secondRequest.applicationId(), OTHER_ACTOR.id());
        assertThat(firstResult.counts().applied()).isOne();
        assertThat(secondResult.counts().applied()).isOne();
        assertThat(firstResult.items().get(0).tagId()).isEqualTo(secondResult.items().get(0).tagId());
        assertThat(auditsFor(first)).isOne();
        assertThat(auditsFor(second)).isOne();
        assertThat(receipts(request.applicationId())).isOne();
    }

    @Test
    void prunesOnlyExpiredReceiptsAndNeverLetsAnInactiveActorWrite() {
        var host = host("expired");
        var candidate = candidate(host);
        var proposal = proposal(ACTOR, Instant.now().plusSeconds(120), candidate);
        var active = apply(proposal, new Confirmation(uuid(), List.of(selection(candidate.candidateId(),
                prefix + "active", host))), ACTOR);
        var expired = apply(proposal, new Confirmation(uuid(), List.of(selection(candidate.candidateId(),
                prefix + "expired", host))), ACTOR);
        jdbc.update("UPDATE host_tag_suggestion_application SET expires_at=? WHERE id=?",
                LocalDateTime.now(ZoneOffset.UTC).minusMinutes(1), expired.applicationId());
        assertCode("TAG_SUGGESTIONS_APPLICATION_EXPIRED",
                () -> applications.get(proposal.proposalId(), expired.applicationId(), ACTOR.id()));

        jdbc.update("UPDATE sys_user SET status=0 WHERE id=?", ACTOR.id());
        var denied = apply(proposal, new Confirmation(uuid(), List.of(selection(candidate.candidateId(),
                prefix + "inactive", host))), ACTOR);
        assertThat(denied.items().get(0).reason()).isEqualTo(Reason.TAG_SUGGESTIONS_ACCESS_DENIED);
        assertThat(denied.items().get(0).retryable()).isFalse();
        assertThat(denied.items().get(0).agentId()).isNull();
        assertThat(receipts(expired.applicationId())).isZero();
        assertThat(receipts(active.applicationId())).isOne();
        assertThat(auditsFor(host)).isEqualTo(2);
    }

    private void addUser(ActiveUser user) {
        jdbc.update("""
                INSERT INTO sys_user(id,username,password,role,status) VALUES(?,?,'hash','USER',1)
                ON DUPLICATE KEY UPDATE status=1
                """, user.id(), user.username());
    }

    private Host host(String suffix) {
        String id = prefix + suffix;
        jdbc.update("INSERT INTO agent(id,hostname,ip,status,registered_at) VALUES(?,?,?,1,CURRENT_TIMESTAMP)", id, suffix, IP);
        jdbc.update("INSERT INTO host_identity(agent_id,generation,active) VALUES(?,1,TRUE)", id);
        return new Host(id, suffix, 1, List.of());
    }

    private static Candidate candidate(Host... hosts) {
        return new Candidate(uuid(), "suggested-name", null, List.of(hosts));
    }

    private TagSuggestionProposal proposal(ActiveUser actor, Instant expiresAt, Candidate... candidates) {
        var proposal = new TagSuggestionProposal(uuid(), expiresAt, List.of(candidates));
        proposals.insert(actor.id(), proposal);
        return proposal;
    }

    private static Selection selection(String id, String name, Host... hosts) {
        return new Selection(id, name, List.of(hosts).stream().map(Host::agentId).toList());
    }

    private TagSuggestionApplication apply(TagSuggestionProposal proposal, Confirmation request, ActiveUser user) {
        return applications.confirm(proposal.proposalId(), request, user, IP);
    }

    private TagSuggestionApplication retry(TagSuggestionProposal proposal, TagSuggestionApplication receipt, String... itemIds) {
        return applications.retry(proposal.proposalId(), receipt.applicationId(), new Retry(List.of(itemIds)), ACTOR, IP);
    }

    private long insertManualTag(String name) {
        jdbc.update("INSERT INTO tag(name,color) VALUES(?,'#123456')", name);
        return jdbc.queryForObject("SELECT id FROM tag WHERE name=?", Long.class, name);
    }

    private int auditsFor(Host host) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE action='ADD_AGENT_TAG' AND detail=?",
                Integer.class, host.agentId());
    }

    private int receipts(String applicationId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM host_tag_suggestion_application WHERE id=?",
                Integer.class, applicationId);
    }

    private void assertNameConflict(TagSuggestionApplication receipt, Host host, String expectedName) {
        var item = receipt.items().get(0);
        assertThat(item.status()).isEqualTo(Status.FAILED);
        assertThat(item.reason()).isEqualTo(Reason.TAG_SUGGESTIONS_TAG_NAME_CONFLICT);
        assertThat(item.retryable()).isFalse();
        assertThat(item.tagName()).isEqualTo(expectedName);
        assertThat(item.tagId()).isNull();
        assertThat(jdbc.queryForList("SELECT tag_id FROM agent_tag WHERE agent_id=?", Long.class, host.agentId())).isEmpty();
        assertThat(auditsFor(host)).isZero();
    }

    private static void assertCode(String code, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(BusinessException.class,
                failure -> assertThat(failure.getErrorCode()).isEqualTo(code));
    }

    private static UsernamePasswordAuthenticationToken auth(ActiveUser user) {
        return new UsernamePasswordAuthenticationToken(user.id(), "", List.of(new SimpleGrantedAuthority("ROLE_USER")));
    }

    private static String uuid() {
        return UUID.randomUUID().toString();
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Test barrier timed out");
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(failure);
        }
    }
}
