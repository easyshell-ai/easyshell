package com.easyshell.server.ai.resource;

import com.easyshell.server.ai.agent.AgentDefinition;
import com.easyshell.server.ai.agent.AgentDefinitionRepository;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.entity.Cluster;
import com.easyshell.server.model.entity.ClusterAgent;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.*;
import com.easyshell.server.security.LiteUserAccess;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import java.util.*;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ResourceAgentServiceTest {
    private final ResourceAgentRepository resources = mock(ResourceAgentRepository.class);
    private final UserRepository accounts = mock(UserRepository.class);
    private final AgentRepository hosts = mock(AgentRepository.class);
    private final ClusterRepository clusters = mock(ClusterRepository.class);
    private final ClusterAgentRepository memberships = mock(ClusterAgentRepository.class);
    private final AgentDefinitionRepository templates = mock(AgentDefinitionRepository.class);
    private JdbcTemplate jdbc;
    private ResourceAgentService service;
    private DataSourceTransactionManager transactions;

    @BeforeEach void setup() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:resource_unit_" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
        jdbc.execute("CREATE TABLE host_identity(agent_id varchar(64) PRIMARY KEY,generation bigint,active boolean)");
        jdbc.execute("CREATE TABLE agent(id varchar(64) PRIMARY KEY)");
        jdbc.execute("CREATE TABLE sys_user(id bigint PRIMARY KEY,status integer)");
        jdbc.execute("CREATE TABLE agent_definitions(name varchar(50) PRIMARY KEY,enabled boolean)");
        jdbc.execute("""
                CREATE TABLE resource_ai_agent(id varchar(64) PRIMARY KEY,resource_type varchar(16),
                    resource_id varchar(64),resource_generation bigint,display_name varchar(128),
                    template_key varchar(50),archived boolean)
                """);
        jdbc.execute("CREATE TABLE cluster(id bigint PRIMARY KEY, membership_revision bigint NOT NULL DEFAULT 1)");
        jdbc.execute("CREATE TABLE cluster_agent(cluster_id bigint, agent_id varchar(64), created_at timestamp)");
        jdbc.execute("CREATE TABLE cluster_rule_current(cluster_id bigint PRIMARY KEY)");
        transactions = new DataSourceTransactionManager(jdbc.getDataSource());
        service = new ResourceAgentService(resources, new LiteUserAccess(accounts), hosts, clusters, templates, jdbc, transactions, false,
                new com.easyshell.server.service.ClusterMembershipService(jdbc));
        for (long id : List.of(1L, 2L)) {
            jdbc.update("INSERT INTO sys_user VALUES(?,1)", id);
            var user = new User(); user.setId(id); user.setStatus(1);
            when(accounts.findById(id)).thenReturn(Optional.of(user));
        }
        when(resources.saveAndFlush(any())).thenAnswer(invocation -> invocation.getArgument(0));
    }

    private Authentication user(long id) {
        return new UsernamePasswordAuthenticationToken(id, null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
    }

    private void host(String id, long generation) {
        jdbc.update("INSERT INTO host_identity VALUES(?,?,true)", id, generation);
        jdbc.update("INSERT INTO agent VALUES(?)", id);
        var host = new Agent(); host.setId(id); host.setHostname(id);
        when(hosts.findById(id)).thenReturn(Optional.of(host));
        when(hosts.existsById(id)).thenReturn(true);
    }

    private ResourceAgent stored(ResourceType type, String id, long generation) {
        var agent = new ResourceAgent(type, id, generation, "name", type == ResourceType.HOST
                ? ResourceAgentService.HOST_TEMPLATE_KEY : ResourceAgentService.CLUSTER_TEMPLATE_KEY);
        jdbc.update("INSERT INTO resource_ai_agent VALUES(?,?,?,?,'name',?,false)",
                agent.getId(), type.name(), id, generation, agent.getTemplateKey());
        when(resources.findById(agent.getId())).thenReturn(Optional.of(agent));
        return agent;
    }

    @Test void validUsersShareIdentityAndMissingTemplateNeverFallsBackToGlobal() {
        host("h", 3);
        var agent = stored(ResourceType.HOST, "h", 3);
        when(resources.findByResourceTypeAndResourceIdAndResourceGeneration(ResourceType.HOST, "h", 3))
                .thenReturn(Optional.of(agent));
        var first = service.resolveOrCreate(ResourceType.HOST, "h", user(1), "local");
        var second = service.resolveOrCreate(ResourceType.HOST, "h", user(2), "other");
        assertThat(first.id()).isEqualTo(second.id());
        assertThat(first.qualification().historyReadable()).isTrue();
        assertThat(first.qualification().reason()).isEqualTo(ResourceQualification.Reason.TEMPLATE_UNAVAILABLE);
        assertThat(second.scope().orElseThrow().userId()).isEqualTo(2L);
        assertThat(first.qualification().conversationAvailable()).isFalse();
        assertThat(first.qualification().executionAvailable()).isFalse();
        verify(templates, never()).findByNameAndEnabledTrue("global");
        verify(resources, never()).saveAndFlush(any());
    }

    @Test void generationChangeArchivesHistoryAndRecreationHasNewIdentity() {
        host("h", 2);
        var old = stored(ResourceType.HOST, "h", 1);
        var history = service.read(old.getId(), user(2), null);
        assertThat(old.isArchived()).isTrue();
        assertThat(history.scope()).isEmpty();
        assertThat(history.qualification().historyReadable()).isTrue();
        assertThat(history.qualification().reason()).isEqualTo(ResourceQualification.Reason.HOST_GENERATION_CHANGED);
        var replacement = service.resolveOrCreate(ResourceType.HOST, "h", user(1), null);
        assertThat(replacement.id()).isNotEqualTo(old.getId());
        assertThat(replacement.resourceGeneration()).isEqualTo(2);
        assertThat(service.read(old.getId(), user(1), null).qualification().resourceState())
                .isEqualTo(ResourceQualification.ResourceState.ARCHIVED);
    }

    @Test void retiredAndDeletedHostsStayReadableButCannotResolveLive() {
        host("h", 1);
        var old = stored(ResourceType.HOST, "h", 1);
        jdbc.update("UPDATE host_identity SET active=false WHERE agent_id='h'");
        when(hosts.existsById("h")).thenReturn(false);
        assertThat(service.read(old.getId(), user(1), null).qualification().historyReadable()).isTrue();
        assertThat(old.isArchived()).isTrue();
        assertThatThrownBy(() -> service.resolveOrCreate(ResourceType.HOST, "h", user(1), null))
                .isInstanceOf(BusinessException.class);
    }

    private ResourceAgent cluster() {
        jdbc.update("INSERT INTO cluster(id) VALUES(7)");
        var cluster = new Cluster(); cluster.setId(7L); cluster.setName("renamable");
        when(clusters.findById(7L)).thenReturn(Optional.of(cluster));
        when(clusters.existsById(7L)).thenReturn(true);
        return stored(ResourceType.CLUSTER, "7", 0);
    }

    private ClusterAgent relation(String id) {
        var relation = new ClusterAgent(); relation.setClusterId(7L); relation.setAgentId(id); return relation;
    }

    private void relations(List<ClusterAgent> values) {
        jdbc.update("DELETE FROM cluster_agent WHERE cluster_id=7");
        for (var value : values) jdbc.update("INSERT INTO cluster_agent(cluster_id,agent_id) VALUES(?,?)",
                value.getClusterId(), value.getAgentId());
    }

    @Test void emptyClusterIsExplicitEmptyImmutableScopeAndP1AlwaysDisablesRunning() {
        var agent = cluster();
        when(templates.findByNameAndEnabledTrue(ResourceAgentService.CLUSTER_TEMPLATE_KEY))
                .thenReturn(Optional.of(new AgentDefinition()));
        var result = service.read(agent.getId(), user(1), null);
        assertThat(result.scope().orElseThrow().hosts()).isEmpty();
        assertThat(result.qualification().reason()).isEqualTo(ResourceQualification.Reason.P1_SCOPE_NOT_ENABLED);
        assertThat(result.qualification().conversationAvailable()).isFalse();
        assertThat(result.qualification().executionAvailable()).isFalse();
    }

    @Test void clusterTargetsAreSortedAndCopiedAndMembershipChangesDoNotMutateOldSnapshot() {
        var agent = cluster(); host("z", 4); host("a", 2);
        var relations = new ArrayList<>(List.of(relation("z"), relation("a")));
        relations(relations);
        var scope = service.read(agent.getId(), user(1), "source").scope().orElseThrow();
        relations.clear();
        relations(relations);
        assertThat(scope.hosts()).containsExactly(new ResourceScope.HostTarget("a", 2), new ResourceScope.HostTarget("z", 4));
        assertThatThrownBy(() -> scope.hosts().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThat(service.read(agent.getId(), user(1), null).scope().orElseThrow().hosts()).isEmpty();
    }

    @Test void badClusterRelationsNeverReturnPartialScope() {
        var agent = cluster(); host("good", 1);
        for (var bad : List.of(relation("missing"), relation("good"), relation(" "))) {
            relations(List.of(relation("good"), bad));
            var result = service.read(agent.getId(), user(1), null);
            assertThat(result.scope()).isEmpty();
            assertThat(result.qualification().historyReadable()).isTrue();
            assertThat(result.qualification().reason()).isEqualTo(ResourceQualification.Reason.CLUSTER_MEMBERSHIP_INVALID);
        }
    }

    @Test void lookupFailureIsExplicitUnavailableAndDoesNotArchive() {
        var agent = cluster();
        jdbc.execute("DROP TABLE cluster_agent");
        var result = service.read(agent.getId(), user(1), null);
        assertThat(result.qualification().reason()).isEqualTo(ResourceQualification.Reason.RESOURCE_LOOKUP_FAILED);
        assertThat(result.scope()).isEmpty();
        assertThat(agent.isArchived()).isFalse();
    }

    @Test void inactiveClusterMemberCannotProducePartialScopeOrArchiveSupervisor() {
        var agent = cluster(); host("good", 1); host("retired", 2);
        jdbc.update("UPDATE host_identity SET active=false WHERE agent_id='retired'");
        relations(List.of(relation("good"), relation("retired")));
        var result = service.read(agent.getId(), user(1), null);
        assertThat(result.scope()).isEmpty();
        assertThat(result.qualification().reason()).isEqualTo(ResourceQualification.Reason.CLUSTER_MEMBERSHIP_INVALID);
        assertThat(agent.isArchived()).isFalse();
    }

    @Test void anonymousAgentDisabledAndUnauthenticatedIdentitiesCannotReadOrCreate() {
        var disabled = new User(); disabled.setId(3L); disabled.setStatus(0);
        when(accounts.findById(3L)).thenReturn(Optional.of(disabled));
        List<Authentication> invalid = Arrays.asList(null,
                new AnonymousAuthenticationToken("key", "anonymousUser", List.of(new SimpleGrantedAuthority("ROLE_ANONYMOUS"))),
                new UsernamePasswordAuthenticationToken("agent-id", null, List.of(new SimpleGrantedAuthority("ROLE_AGENT"))),
                new UsernamePasswordAuthenticationToken(1L, null), user(3), user(99));
        for (var auth : invalid) {
            assertThatThrownBy(() -> service.read("any", auth, null)).isInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> service.resolveOrCreate(ResourceType.HOST, "h", auth, null)).isInstanceOf(BusinessException.class);
        }
        verifyNoInteractions(resources, hosts, clusters, memberships, templates);
    }

    @Test void noZeroHostGenerationOrNonCanonicalClusterIdentity() {
        jdbc.update("INSERT INTO host_identity VALUES('h',0,true)");
        assertThatThrownBy(() -> service.resolveOrCreate(ResourceType.HOST, "h", user(1), null)).isInstanceOf(BusinessException.class);
        for (String id : List.of("07", "+7", "0", "-1", "garbage")) {
            assertThatThrownBy(() -> service.resolveOrCreate(ResourceType.CLUSTER, id, user(1), null)).isInstanceOf(BusinessException.class);
        }
    }

    @Test void revalidateReadScopeRejectsHostGenerationChangeAndForgedIdentity() {
        enableTemplates();
        host("h", 2);
        var agent = stored(ResourceType.HOST, "h", 2);
        var expected = service.read(agent.getId(), user(1), "source").scope().orElseThrow();
        assertThat(service.revalidateReadScope(expected)).isEqualTo(expected);
        var forged = new ResourceScope(agent.getId(), ResourceType.HOST, "another", 2, 1L, "source", expected.hosts());
        assertThatThrownBy(() -> service.revalidateReadScope(forged))
                .isInstanceOfSatisfying(BusinessException.class, ex -> assertThat(ex.getCode()).isEqualTo(409));
        jdbc.update("UPDATE host_identity SET generation=3 WHERE agent_id='h'");
        assertThatThrownBy(() -> service.revalidateReadScope(expected)).isInstanceOf(BusinessException.class);
        assertThat(agent.isArchived()).isFalse(); // read-only validation never mutates history
    }

    @Test void revalidateReadScopeRejectsMemberAdditionRemovalAndGenerationChangeWithoutExpanding() {
        enableTemplates();
        var agent = cluster(); host("a", 1); host("b", 2);
        relations(List.of(relation("a")));
        var expected = service.read(agent.getId(), user(1), null).scope().orElseThrow();
        assertThat(service.revalidateReadScope(expected)).isEqualTo(expected);
        relations(List.of(relation("a"), relation("b")));
        assertThatThrownBy(() -> service.revalidateReadScope(expected)).isInstanceOf(BusinessException.class);
        relations(List.of());
        assertThatThrownBy(() -> service.revalidateReadScope(expected)).isInstanceOf(BusinessException.class);
        relations(List.of(relation("a")));
        jdbc.update("UPDATE host_identity SET generation=2 WHERE agent_id='a'");
        assertThatThrownBy(() -> service.revalidateReadScope(expected)).isInstanceOf(BusinessException.class);
        assertThat(expected.hosts()).containsExactly(new ResourceScope.HostTarget("a", 1));
    }

    @Test void revalidateReadScopeRejectsDisabledActorAndUnavailableResource() {
        enableTemplates();
        var agent = cluster();
        var expected = service.read(agent.getId(), user(1), null).scope().orElseThrow();
        var disabled = new User(); disabled.setId(1L); disabled.setStatus(0);
        when(accounts.findById(1L)).thenReturn(Optional.of(disabled));
        assertThatThrownBy(() -> service.revalidateReadScope(expected))
                .isInstanceOfSatisfying(BusinessException.class, ex -> assertThat(ex.getCode()).isEqualTo(403));
        disabled.setStatus(1);
        jdbc.update("DELETE FROM cluster WHERE id=7");
        assertThatThrownBy(() -> service.revalidateReadScope(expected))
                .isInstanceOfSatisfying(BusinessException.class, ex -> assertThat(ex.getCode()).isEqualTo(409));
        assertThat(agent.isArchived()).isFalse();
    }

    private void enableTemplates() {
        jdbc.update("INSERT INTO agent_definitions VALUES(?,true),(?,true)",
                ResourceAgentService.HOST_TEMPLATE_KEY, ResourceAgentService.CLUSTER_TEMPLATE_KEY);
        when(templates.findByNameAndEnabledTrue(anyString())).thenReturn(Optional.of(new AgentDefinition()));
    }

    @Test void sameMembersAfterRealRemoveAndReaddCannotReviveFrozenScope() {
        enableTemplates();
        var agent = cluster(); host("a", 1);
        var central = new com.easyshell.server.service.ClusterMembershipService(jdbc);
        var writer = new TransactionTemplate(transactions);
        writer.executeWithoutResult(status -> central.addAgents(7L, List.of("a")));
        var frozen = service.read(agent.getId(), user(1), "source").scope().orElseThrow();
        writer.executeWithoutResult(status -> central.removeAgent(7L, "a"));
        writer.executeWithoutResult(status -> central.addAgents(7L, List.of("a")));
        var current = service.read(agent.getId(), user(1), "source").scope().orElseThrow();
        assertThat(current.hosts()).isEqualTo(frozen.hosts());
        assertThat(current.membershipRevision()).isEqualTo(frozen.membershipRevision() + 2);
        assertThat(current.resourceAgentId()).isEqualTo(frozen.resourceAgentId());
        assertThatThrownBy(() -> service.revalidateReadScope(frozen))
                .isInstanceOfSatisfying(BusinessException.class, ex -> assertThat(ex.getCode()).isEqualTo(409));
        assertThat(service.revalidateReadScope(current)).isEqualTo(current);
        assertThat(agent.isArchived()).isFalse();
    }

    @Test void bindingHoldsParentThroughActionSoConcurrentMembershipWriterWaits() throws Exception {
        var agent = cluster(); host("a", 1);
        jdbc.update("INSERT INTO cluster_agent(cluster_id,agent_id) VALUES(7,'a')");
        var central = new com.easyshell.server.service.ClusterMembershipService(jdbc);
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var attempted = new java.util.concurrent.CountDownLatch(1);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var binding = pool.submit(() -> service.withCurrentResource(agent.getId(), user(1), null, view -> {
                entered.countDown();
                try {
                    if (!release.await(10, java.util.concurrent.TimeUnit.SECONDS)) throw new IllegalStateException("Test timeout");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt(); throw new IllegalStateException(e);
                }
                return view.scope().orElseThrow().membershipRevision();
            }));
            assertThat(entered.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            var mutation = pool.submit(() -> {
                attempted.countDown();
                new TransactionTemplate(transactions).executeWithoutResult(status -> central.removeAgent(7L, "a"));
            });
            assertThat(attempted.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> mutation.get(150, java.util.concurrent.TimeUnit.MILLISECONDS))
                    .isInstanceOf(java.util.concurrent.TimeoutException.class);
            release.countDown();
            assertThat(binding.get(10, java.util.concurrent.TimeUnit.SECONDS)).isOne();
            mutation.get(10, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(jdbc.queryForObject("SELECT membership_revision FROM cluster WHERE id=7", Long.class)).isEqualTo(2);
        } finally {
            release.countDown(); pool.shutdownNow();
            assertThat(pool.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test void chatFlagEnablesOnlyReadOnlyConversationWithActiveResourceAndTemplate() {
        host("h", 1); enableTemplates();
        var agent = stored(ResourceType.HOST, "h", 1);
        var disabled = service.readForUserId(agent.getId(), 1L, null);
        assertThat(disabled.qualification().conversationAvailable()).isFalse();
        assertThat(disabled.qualification().reason()).isEqualTo(ResourceQualification.Reason.P1_SCOPE_NOT_ENABLED);
        var enabled = new ResourceAgentService(resources, new LiteUserAccess(accounts), hosts, clusters,
                templates, jdbc, transactions, true, new com.easyshell.server.service.ClusterMembershipService(jdbc));
        var available = enabled.readForUserId(agent.getId(), 1L, null);
        assertThat(available.qualification().conversationAvailable()).isTrue();
        assertThat(available.qualification().executionAvailable()).isFalse();
        assertThat(available.qualification().reason()).isEqualTo(ResourceQualification.Reason.READ_ONLY_AVAILABLE);
        // Internal read-tool validation is independent of chat admission's flag.
        assertThat(service.revalidateReadScope(available.scope().orElseThrow())).isEqualTo(available.scope().orElseThrow());
        jdbc.update("UPDATE agent_definitions SET enabled=false");
        when(templates.findByNameAndEnabledTrue(anyString())).thenReturn(Optional.empty());
        var missing = enabled.readForUserId(agent.getId(), 1L, null);
        assertThat(missing.qualification().conversationAvailable()).isFalse();
        assertThat(missing.qualification().reason()).isEqualTo(ResourceQualification.Reason.TEMPLATE_UNAVAILABLE);
        assertThat(missing.qualification().historyReadable()).isTrue();
        assertThatThrownBy(() -> enabled.revalidateReadScope(available.scope().orElseThrow())).isInstanceOf(BusinessException.class);
    }

    @Test void enabledChatFlagCannotEnableRetiredResourceOrIncompleteCluster() {
        host("h", 2); enableTemplates();
        var old = stored(ResourceType.HOST, "h", 1);
        var enabled = new ResourceAgentService(resources, new LiteUserAccess(accounts), hosts, clusters,
                templates, jdbc, transactions, true, new com.easyshell.server.service.ClusterMembershipService(jdbc));
        assertThat(enabled.readForUserId(old.getId(), 1L, null).qualification().conversationAvailable()).isFalse();
        var cluster = cluster();
        relations(List.of(relation("missing")));
        var unavailable = enabled.readForUserId(cluster.getId(), 1L, null);
        assertThat(unavailable.qualification().conversationAvailable()).isFalse();
        assertThat(unavailable.qualification().executionAvailable()).isFalse();
        assertThat(unavailable.qualification().reason()).isEqualTo(ResourceQualification.Reason.CLUSTER_MEMBERSHIP_INVALID);
    }

    @Test void internalReadForUserIdSharesValidLiteAccessAndKeepsP1RuntimeDisabled() {
        host("h", 1);
        var agent = stored(ResourceType.HOST, "h", 1);
        var result = service.readForUserId(agent.getId(), 2L, "internal-source");
        assertThat(result.id()).isEqualTo(agent.getId());
        assertThat(result.scope().orElseThrow().userId()).isEqualTo(2L);
        assertThat(result.scope().orElseThrow().sourceIp()).isEqualTo("internal-source");
        assertThat(result.qualification().historyReadable()).isTrue();
        assertThat(result.qualification().conversationAvailable()).isFalse();
        assertThat(result.qualification().executionAvailable()).isFalse();
    }

    @Test void internalReadForUserIdRejectsDisabledMissingAndAnonymousActorBeforeResourceLookup() {
        var disabled = new User(); disabled.setId(3L); disabled.setStatus(0);
        when(accounts.findById(3L)).thenReturn(Optional.of(disabled));
        for (Long actor : Arrays.asList(null, 0L, -1L)) {
            assertThatThrownBy(() -> service.readForUserId("any", actor, null))
                    .isInstanceOfSatisfying(BusinessException.class, ex -> assertThat(ex.getCode()).isEqualTo(401));
        }
        for (Long actor : Arrays.asList(3L, 99L)) {
            assertThatThrownBy(() -> service.readForUserId("any", actor, null))
                    .isInstanceOfSatisfying(BusinessException.class, ex -> assertThat(ex.getCode()).isEqualTo(403));
        }
        verifyNoInteractions(resources, hosts, clusters, memberships, templates);
    }

    @Test void internalReadForUserIdPreservesRetiredHistoryAndProbeFailureFallback() {
        host("h", 2);
        var old = stored(ResourceType.HOST, "h", 1);
        var history = service.readForUserId(old.getId(), 2L, null);
        assertThat(history.qualification().historyReadable()).isTrue();
        assertThat(history.qualification().reason()).isEqualTo(ResourceQualification.Reason.HOST_GENERATION_CHANGED);
        assertThat(history.scope()).isEmpty();
        var cluster = cluster();
        jdbc.execute("DROP TABLE cluster_agent");
        var fallback = service.readForUserId(cluster.getId(), 1L, null);
        assertThat(fallback.qualification().historyReadable()).isTrue();
        assertThat(fallback.qualification().reason()).isEqualTo(ResourceQualification.Reason.RESOURCE_LOOKUP_FAILED);
        assertThat(fallback.scope()).isEmpty();
    }

    @Test void bindingActionAllowsEmptyClusterWithoutTemplateAndPreservesRealQualification() {
        var agent = cluster();
        var result = service.withCurrentResource(agent.getId(), user(2), "source", view -> {
            assertThat(view.scope().orElseThrow().hosts()).isEmpty();
            assertThat(view.scope().orElseThrow().userId()).isEqualTo(2L);
            assertThat(view.qualification().reason()).isEqualTo(ResourceQualification.Reason.TEMPLATE_UNAVAILABLE);
            assertThat(view.qualification().conversationAvailable()).isFalse();
            assertThat(view.qualification().executionAvailable()).isFalse();
            return "saved";
        });
        assertThat(result).isEqualTo("saved");
    }

    @Test void bindingActionNeverRunsForRetiredOrIncompleteResource() {
        host("h", 2);
        var old = stored(ResourceType.HOST, "h", 1);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        assertThatThrownBy(() -> service.withCurrentResource(old.getId(), user(1), null, view -> calls.incrementAndGet()))
                .isInstanceOf(BusinessException.class);
        var cluster = cluster();
        relations(List.of(relation("missing")));
        assertThatThrownBy(() -> service.withCurrentResource(cluster.getId(), user(1), null, view -> calls.incrementAndGet()))
                .isInstanceOf(BusinessException.class);
        assertThat(calls.get()).isZero();
    }

    @Test void missingOrDisabledTemplateRejectsFrozenReadScopeButHistoryRemainsReadable() {
        host("h", 1);
        var agent = stored(ResourceType.HOST, "h", 1);
        enableTemplates();
        var scope = service.read(agent.getId(), user(1), null).scope().orElseThrow();
        assertThat(service.revalidateReadScope(scope)).isEqualTo(scope);
        jdbc.update("DELETE FROM agent_definitions");
        when(templates.findByNameAndEnabledTrue(anyString())).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.revalidateReadScope(scope))
                .isInstanceOfSatisfying(BusinessException.class, ex -> assertThat(ex.getCode()).isEqualTo(409));
        assertThat(service.read(agent.getId(), user(1), null).qualification().historyReadable()).isTrue();
    }

    @Test void revalidationSuspendsRepeatableReadCallerAndUsesFreshReadCommittedTransaction() {
        enableTemplates(); host("h", 1);
        var agent = stored(ResourceType.HOST, "h", 1);
        var scope = service.read(agent.getId(), user(1), null).scope().orElseThrow();
        var outer = new TransactionTemplate(transactions);
        outer.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        outer.executeWithoutResult(status -> {
            assertThat(jdbc.queryForObject("SELECT generation FROM host_identity WHERE agent_id='h'", Long.class)).isEqualTo(1L);
            assertThat(service.revalidateReadScope(scope)).isEqualTo(scope);
            var writer = new TransactionTemplate(transactions);
            writer.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            writer.executeWithoutResult(inner -> jdbc.update("UPDATE host_identity SET generation=2 WHERE agent_id='h'"));
            // Caller still sees its old snapshot. Revalidation must not join it.
            assertThat(jdbc.queryForObject("SELECT generation FROM host_identity WHERE agent_id='h'", Long.class)).isEqualTo(1L);
            assertThatThrownBy(() -> service.revalidateReadScope(scope)).isInstanceOf(BusinessException.class);
            assertThat(status.isRollbackOnly()).isFalse();
        });
    }

    @Test void failedProbeRollbackDoesNotPoisonHistoryOrCallerTransaction() {
        var agent = cluster();
        jdbc.execute("DROP TABLE cluster_agent");
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            var history = service.read(agent.getId(), user(1), null);
            assertThat(history.qualification().historyReadable()).isTrue();
            assertThat(history.qualification().reason()).isEqualTo(ResourceQualification.Reason.RESOURCE_LOOKUP_FAILED);
            assertThat(status.isRollbackOnly()).isFalse();
        });
    }
}
