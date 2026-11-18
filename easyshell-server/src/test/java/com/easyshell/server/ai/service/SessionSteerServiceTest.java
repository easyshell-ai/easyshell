package com.easyshell.server.ai.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SessionSteerServiceTest {
    @Test
    void drainsOnlyTheRequestedSessionAndKeepsOrder() {
        SessionSteerService service = new SessionSteerService();
        service.enqueue("s1", " first ");
        service.enqueue("s1", "second");
        service.enqueue("s2", "other");
        assertThat(service.hasPending("s1")).isTrue();
        assertThat(service.drain("s1")).containsExactly("first", "second");
        assertThat(service.hasPending("s1")).isFalse();
        assertThat(service.drain("s2")).containsExactly("other");
    }

    @Test
    void rejectsAfterCloseAndReturnsAcceptedItemsAtomically() {
        SessionSteerService service = new SessionSteerService();
        service.open("s1");
        assertThat(service.accept("s1", "first")).isNotNull();
        assertThat(service.closeAndDrain("s1")).containsExactly("first");
        assertThat(service.accept("s1", "late")).isNull();
    }

    @Test
    void ignoresBlankAndBoundsAQueue() {
        SessionSteerService service = new SessionSteerService();
        service.enqueue("s1", "  ");
        service.enqueue("s1", null);
        assertThat(service.drain("s1")).isEmpty();
        for (int i = 0; i < 25; i++) service.enqueue("s1", "m" + i);
        assertThat(service.drain("s1")).hasSize(20).first().isEqualTo("m5");
    }
}
