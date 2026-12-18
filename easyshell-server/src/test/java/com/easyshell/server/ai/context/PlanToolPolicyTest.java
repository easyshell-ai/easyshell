package com.easyshell.server.ai.context;

import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class PlanToolPolicyTest {
    private ToolCallback callback(String name) {
        ToolCallback callback = mock(ToolCallback.class);
        when(callback.getToolDefinition()).thenReturn(ToolDefinition.builder().name(name)
                .description("test").inputSchema("{\"type\":\"object\"}").build());
        return callback;
    }

    @Test void unknownMethodsAndForgedOriginCannotGrantPlanCapabilities() {
        var read = callback("listRecentTasks");
        var write = callback("createTask");
        var future = callback("futureReadTool");
        assertThat(PlanToolPolicy.register(ChatExecutionMode.PLAN, PlanToolPolicy.Origin.TASKS,
                new ToolCallback[]{read, write, future})).containsExactly(read);
        assertThat(PlanToolPolicy.register(ChatExecutionMode.PLAN, PlanToolPolicy.Origin.WEB_FETCH,
                new ToolCallback[]{read})).isEmpty();
        verify(read, never()).call(anyString());
        verify(write, never()).call(anyString());
    }

    @Test void onlyTrustedContextDelegationOriginGrantsDelegation() {
        var delegate = callback("delegateTask");
        assertThat(PlanToolPolicy.register(ChatExecutionMode.PLAN, PlanToolPolicy.Origin.TRUSTED_DELEGATION,
                new ToolCallback[]{delegate})).containsExactly(delegate);
        assertThat(PlanToolPolicy.register(ChatExecutionMode.PLAN, PlanToolPolicy.Origin.SCOPED_READ,
                new ToolCallback[]{delegate})).isEmpty();
    }

    @Test void buildRetainsExistingGateCallbacks() {
        var write = callback("executeScript");
        var callbacks = new ToolCallback[]{write};
        assertThat(PlanToolPolicy.register(ChatExecutionMode.BUILD, PlanToolPolicy.Origin.SCOPED_OPERATIONS,
                callbacks)).isSameAs(callbacks);
    }

    @Test void neitherALegacyWriteNorAFormNamesakeCanEnterTheRegistryEvenWithTheCorrectOrigin() {
        var callbacks = new ToolCallback[]{callback("startSecurityInvestigation"), callback("createOpsPlan"),
                callback("prepareOpsPlan"), callback("openManualOpsPlan"), callback("prepareSecurityInvestigation")};
        for (var origin : PlanToolPolicy.Origin.values()) {
            assertThat(PlanToolPolicy.register(ChatExecutionMode.PLAN, origin, callbacks)).isEmpty();
            assertThat(PlanToolPolicy.register(ChatExecutionMode.BUILD, origin, callbacks)).isEmpty();
            for (var callback : callbacks) {
                assertThat(PlanToolPolicy.isRead(origin, callback.getToolDefinition().name())).isFalse();
            }
        }
    }

    @Test void clusterMutationsStayOutOfPlanAndReadOrigin() {
        var add = callback("requestAddClusterMembers");
        var remove = callback("requestRemoveClusterMember");
        var create = callback("requestCreateCluster");
        var update = callback("requestUpdateCluster");
        var delete = callback("requestDeleteCluster");
        var mutations = new ToolCallback[]{add, remove, create, update, delete};
        assertThat(PlanToolPolicy.register(ChatExecutionMode.PLAN, PlanToolPolicy.Origin.CLUSTERS, mutations)).isEmpty();
        assertThat(PlanToolPolicy.register(ChatExecutionMode.PLAN, PlanToolPolicy.Origin.CLUSTER_MUTATIONS, mutations)).isEmpty();
        assertNotReads(mutations);
        assertThat(PlanToolPolicy.register(ChatExecutionMode.BUILD, PlanToolPolicy.Origin.CLUSTER_MUTATIONS,
                mutations)).containsExactly(mutations);
    }

    @Test void hostTagAndScriptMutationsStayOutOfPlan() {
        var addTag = callback("requestAddHostTag");
        var removeTag = callback("requestRemoveHostTag");
        var createScript = callback("requestCreateScript");
        assertThat(PlanToolPolicy.register(ChatExecutionMode.PLAN, PlanToolPolicy.Origin.HOST_TAGS,
                new ToolCallback[]{addTag, removeTag})).isEmpty();
        assertThat(PlanToolPolicy.register(ChatExecutionMode.PLAN, PlanToolPolicy.Origin.SCRIPTS,
                new ToolCallback[]{createScript})).isEmpty();
        assertNotReads(addTag, removeTag, createScript);
    }

    @Test void inventoryPlanningCanReadButCannotChangeInventoryOrHostTags() {
        var read = callback("listSoftwareInventory");
        var tools = new ToolCallback[]{read, callback("saveSoftwareInventoryEntry"),
                callback("deleteSoftwareInventoryEntry"), callback("requestAddSelectedHostTag")};
        assertThat(PlanToolPolicy.register(ChatExecutionMode.PLAN, PlanToolPolicy.Origin.SCOPED_INVENTORY, tools))
                .containsExactly(read);
        assertThat(PlanToolPolicy.register(ChatExecutionMode.BUILD, PlanToolPolicy.Origin.SCOPED_INVENTORY, tools))
                .containsExactly(tools);
    }

    private void assertNotReads(ToolCallback... callbacks) {
        for (var origin : PlanToolPolicy.Origin.values()) {
            for (var callback : callbacks) {
                assertThat(PlanToolPolicy.isRead(origin, callback.getToolDefinition().name())).isFalse();
            }
        }
    }

    @Test void readClassificationRequiresReviewedOriginAndNeverGrantsDispatchOrDelegation() {
        var read = callback("getTaskStatus");
        var readHost = callback("listHosts");
        var dispatch = callback("executeScript");
        var create = callback("createTask");
        var delegate = callback("delegateTask");
        var future = callback("futureReadTool");
        assertThat(PlanToolPolicy.isRead(PlanToolPolicy.Origin.SCOPED_OPERATIONS, read.getToolDefinition().name())).isTrue();
        assertThat(PlanToolPolicy.isRead(PlanToolPolicy.Origin.HOSTS, readHost.getToolDefinition().name())).isTrue();
        assertThat(PlanToolPolicy.isRead(PlanToolPolicy.Origin.SHELL, readHost.getToolDefinition().name())).isFalse();
        assertNotReads(dispatch, create, delegate, future);
        verify(dispatch, never()).call(anyString());
        verify(create, never()).call(anyString());
        verify(delegate, never()).call(anyString());
    }
}
