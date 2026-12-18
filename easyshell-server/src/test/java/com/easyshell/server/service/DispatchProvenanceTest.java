package com.easyshell.server.service;

import com.easyshell.server.ai.resource.*;
import com.easyshell.server.model.dto.*;
import com.easyshell.server.model.entity.DispatchConfirmation;
import org.junit.jupiter.api.Test;
import java.time.LocalDateTime;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

class DispatchProvenanceTest {
    private final DispatchProvenanceCodec codec = new DispatchProvenanceCodec();
    private final DispatchConfirmationHmac hmac = new DispatchConfirmationHmac(Base64.getEncoder().encodeToString(new byte[32]));

    private DispatchProvenance resource() {
        var hosts = new ArrayList<>(List.of(new ResourceScope.HostTarget("z", 7), new ResourceScope.HostTarget("a", 3)));
        var scope = new ResourceScope("binding", ResourceType.CLUSTER, "7", 0, 42L, "192.0.2.1", hosts, 9);
        hosts.clear();
        return new DispatchProvenance(1, DispatchProvenance.Mode.RESOURCE, 42L,
                DispatchSource.chatSession("session", "192.0.2.1"), "session", null, null, null, null, 0, 0, scope);
    }

    @Test void strictRoundTripAndDefensiveCopy() {
        var p = resource();
        assertThat(p.allowedTargets()).containsExactly(new TaskTargetSnapshot.Target("a", 3), new TaskTargetSnapshot.Target("z", 7));
        assertThat(codec.decode(codec.encode(p))).isEqualTo(p);
        assertThatThrownBy(() -> p.resourceScope().hosts().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> codec.decode(codec.encode(p).replace("\"version\":1", "\"version\":1,\"version\":1")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> codec.decode(codec.encode(p).replace("\"RESOURCE\"", "\"GLOBAL\"")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> codec.decode(codec.encode(p).replace("\"membershipRevision\":9", "\"membershipRevision\":null")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void v2CoversSourceActorScopeAndSignatureVersionWhileV1RemainsGlobal() {
        var c = confirmation();
        c.setSignatureVersion(2); c.setProvenanceJson(codec.encode(resource())); c.setIntentHmac(hmac.sign(c));
        assertThat(hmac.valid(c)).isTrue();
        String json = c.getProvenanceJson();
        for (String mutated : List.of(json.replace("\"membershipRevision\":9", "\"membershipRevision\":10"),
                json.replace("\"session\"", "\"another\""), json.replace("\"generation\":3", "\"generation\":4"),
                codec.encode(DispatchProvenance.global(42L)))) {
            c.setProvenanceJson(mutated); assertThat(hmac.valid(c)).isFalse();
        }
        c.setProvenanceJson(json); c.setSignatureVersion(1); assertThat(hmac.valid(c)).isFalse();
        c.setProvenanceJson(null); c.setIntentHmac(hmac.sign(c)); assertThat(hmac.valid(c)).isTrue();
        c.setSignatureVersion(2); assertThat(hmac.valid(c)).isFalse();
        c.setSignatureVersion(33); assertThat(hmac.valid(c)).isFalse();
    }

    private DispatchConfirmation confirmation() {
        var c = new DispatchConfirmation(); c.setId("confirmation"); c.setPendingTaskId("pending"); c.setSubmittedBy(42L);
        c.setSubmittedUsername("alice"); c.setSource("ai_team"); c.setScriptType("shell"); c.setFinalScript("synthetic");
        c.setTargetsJson("[{\"agentId\":\"a\",\"generation\":3}]"); c.setTimeoutSeconds(60);
        c.setScriptPreview("synthetic"); c.setRiskLevel("HIGH"); c.setCreatedAt(LocalDateTime.now());
        c.setExpiresAt(c.getCreatedAt().plusMinutes(15)); return c;
    }

    private ResourceScope host(String id, long generation) {
        return new ResourceScope("binding-" + id, ResourceType.HOST, id, generation, 42L,
                "192.0.2.1", List.of(new ResourceScope.HostTarget(id, generation)));
    }

    private DispatchProvenance selected(List<ResourceScope> proofs) {
        return new DispatchProvenance(2, DispatchProvenance.Mode.HOST_SELECTION, 42L,
                DispatchSource.chatSession("session", "192.0.2.1"), "session", null, null, null, null, 0, 0, null, proofs);
    }

    @Test void hostSelectionsCanonicalizeAllProofsAndNeverBecomeGlobal() {
        var input = new ArrayList<>(List.of(host("z", 7), host("a", 3)));
        var p = selected(input); input.clear();
        assertThat(p.resourceBound()).isTrue();
        assertThat(p.resourceScope()).isNull();
        assertThat(p.resourceProofs()).containsExactly(host("a", 3), host("z", 7));
        assertThat(p.allowedTargets()).containsExactly(new TaskTargetSnapshot.Target("a", 3), new TaskTargetSnapshot.Target("z", 7));
        assertThat(codec.decode(codec.encode(p))).isEqualTo(p);
        assertThat(p.canonical()).isEqualTo(selected(List.of(host("a", 3), host("z", 7))).canonical());
        assertThatThrownBy(() -> selected(List.of())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> selected(List.of(host("a", 3), host("a", 3)))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> selected(List.of(resource().resourceScope()))).isInstanceOf(IllegalArgumentException.class);
        assertThat(codec.encode(resource())).doesNotContain("hostProofs");
    }

    @Test void confirmationSignatureBindsEveryProofFinalIntentAndTargetGeneration() {
        var c = confirmation(); c.setSignatureVersion(2);
        c.setProvenanceJson(codec.encode(selected(List.of(host("a", 3), host("z", 7)))));
        c.setIntentHmac(hmac.sign(c));
        assertThat(hmac.valid(c)).isTrue();
        String original = c.getProvenanceJson();
        c.setProvenanceJson(codec.encode(selected(List.of(host("a", 3), host("z", 8)))));
        assertThat(hmac.valid(c)).isFalse();
        c.setProvenanceJson(codec.encode(selected(List.of(host("a", 3)))));
        assertThat(hmac.valid(c)).isFalse();
        c.setProvenanceJson(codec.encode(DispatchProvenance.global(42L)));
        assertThat(hmac.valid(c)).isFalse();
        c.setProvenanceJson(original); c.setFinalScript("changed");
        assertThat(hmac.valid(c)).isFalse();
        c.setFinalScript("synthetic"); c.setTargetsJson("[{\"agentId\":\"a\",\"generation\":4}]");
        assertThat(hmac.valid(c)).isFalse();
    }

    @Test void incidentIdentityIsRequiredAndSignedOnlyOnTheIncidentSelectionVersion() {
        var p = new DispatchProvenance(3, DispatchProvenance.Mode.HOST_SELECTION, 42L,
                DispatchSource.chatSession("session", "192.0.2.1"), "session", null, null, null, null,
                0, 0, null, List.of(host("a", 3)), new DispatchProvenance.Incident(4, 2, 6, "first"));
        var encoded = codec.encode(p);
        assertThat(codec.decode(encoded)).isEqualTo(p);
        var c = confirmation();
        c.setSignatureVersion(2);
        c.setProvenanceJson(encoded);
        c.setIntentHmac(hmac.sign(c));
        assertThat(hmac.valid(c)).isTrue();
        var legacy = codec.encode(selected(p.hostProofs()));
        assertThat(legacy).doesNotContain("incident");
        for (String changed : List.of(legacy, encoded.replace("\"planId\":4", "\"planId\":5"),
                encoded.replace("\"planVersion\":2", "\"planVersion\":3"),
                encoded.replace("\"incidentId\":6", "\"incidentId\":7"), encoded.replace("first", "next"))) {
            c.setProvenanceJson(changed);
            assertThat(hmac.valid(c)).isFalse();
        }
        assertThatThrownBy(() -> codec.decode(encoded.replace("\"version\":3", "\"version\":2")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> codec.decode(legacy.replace("\"version\":2", "\"version\":3")))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
