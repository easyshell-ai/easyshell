package com.easyshell.server.ai.orchestrator;

import org.junit.jupiter.api.Test;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import static org.assertj.core.api.Assertions.*;

class PlanConfirmationManagerTest {
    private final PlanConfirmationManager manager=new PlanConfirmationManager();

    @Test void actualExecutionActorConfirmsExactlyOnce() {
        var plan=manager.waitForConfirmation("shared-session",2L,10);
        assertThat(manager.confirm("shared-session",plan.planId(),1L)).isFalse();
        assertThat(manager.confirm("shared-session",plan.planId())).isFalse();
        assertThat(plan.future()).isNotDone();
        assertThat(manager.confirm("shared-session",plan.planId(),2L)).isTrue();
        assertThat(plan.future().join()).isTrue();
        assertThat(manager.reject("shared-session",plan.planId(),2L)).isFalse();
    }

    @Test void staleAndCrossSessionEvidenceCannotConfirmReplacement() {
        var old=manager.waitForConfirmation("s",1L,10);
        assertThatThrownBy(()->manager.waitForConfirmation("s",2L,10)).isInstanceOf(IllegalStateException.class);
        old.future().cancel(false);
        var current=manager.waitForConfirmation("s",2L,10);
        var other=manager.waitForConfirmation("other",2L,10);
        assertThat(manager.confirm("s",old.planId(),2L)).isFalse();
        assertThat(manager.confirm("s",other.planId(),2L)).isFalse();
        assertThat(manager.confirm("s",null,2L)).isFalse();
        assertThat(manager.reject("s",current.planId(),2L)).isTrue();
        assertThat(current.future().join()).isFalse();
        other.future().cancel(false);
    }

    @Test void timeoutCannotBeReplayed() {
        var old=manager.waitForConfirmation("s",1L,1);
        assertThat(old.future()).failsWithin(Duration.ofSeconds(3))
                .withThrowableOfType(ExecutionException.class).withCauseInstanceOf(TimeoutException.class);
        var current=manager.waitForConfirmation("s",1L,10);
        assertThat(manager.confirm("s",old.planId(),1L)).isFalse();
        assertThat(current.future()).isNotDone();current.future().cancel(false);
    }

    @Test void checkpointsBindActorAndExpireWithoutImplicitApproval() {
        var checkpoint=manager.waitForStepCheckpoint("s",3,2L,10);
        assertThatThrownBy(()->manager.confirmStepCheckpoint("s",3,1L))
                .isInstanceOf(com.easyshell.server.common.exception.BusinessException.class);
        assertThat(checkpoint).isNotDone();
        manager.rejectStepCheckpoint("s",3,2L);
        assertThat(checkpoint.join()).isFalse();
        assertThatThrownBy(()->manager.confirmStepCheckpoint("s",3,2L))
                .isInstanceOf(com.easyshell.server.common.exception.BusinessException.class);
    }
}
