package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiScheduledTask;
import com.easyshell.server.common.exception.BusinessException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ScheduledScriptIntentTest {
    @Test
    void persistedIntentBindsExactScriptAndRuntimeWithoutStoringTheScript() throws Exception {
        var task = schedule();
        task.setScriptTemplate("echo 'private-測定'\n");
        var intent = ScheduledScriptIntent.of(task, false, ScheduledScriptIntent.script(task));
        var json = new ObjectMapper();
        String stored = json.writeValueAsString(intent);
        assertThat(stored).doesNotContain("private", "echo");
        var read = json.readValue(stored, ScheduledScriptIntent.class);
        assertThat(read.matches(task)).isTrue();
        assertThat(new ScheduledScriptIntent(7, 1, false, read.digest(), "other", 120).matches(task)).isFalse();
        assertThat(new ScheduledScriptIntent(7, 1, false, read.digest(), "shell", 600).matches(task)).isFalse();
        task.setScriptTemplate(task.getScriptTemplate().strip());
        assertThat(read.matches(task)).isFalse();
        assertThatThrownBy(() -> ScheduledScriptIntent.of(task, false, "echo another"))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void builtInContentAndCreatorReviewAreRecheckedEvenAtTheSameVersion() {
        var task = schedule();
        task.setScriptTemplate(" ");
        var intent = ScheduledScriptIntent.of(task, false, AiSchedulerService.getBuiltInTemplate("disk"));
        assertThat(intent.matches(task)).isTrue();
        task.setTaskType("inspect");
        assertThat(intent.matches(task)).isFalse();
        task.setTaskType("disk");
        task.setExecutionUserId(8L);
        assertThat(intent.matches(task)).isFalse();
        task.setCreatedBy(8L);
        assertThat(intent.matches(task)).isFalse();
        task.setTaskType(AiScheduledTask.SECURITY_SCAN);
        task.setScriptTemplate("echo test");
        assertThat(ScheduledScriptIntent.script(task)).isNull();
    }

    @Test
    void explicitManualRunMayStartWhileDisabledButCannotFollowAnEditOrToggle() {
        var task = schedule();
        String script = ScheduledScriptIntent.script(task);
        var automatic = ScheduledScriptIntent.of(task, false, script);
        task.setEnabled(false);
        assertThat(automatic.matches(task)).isFalse();
        var manual = ScheduledScriptIntent.of(task, true, script);
        assertThat(manual.matches(task)).isTrue();
        task.setEnabled(true);
        task.setDefinitionVersion(task.getDefinitionVersion() + 1);
        assertThat(manual.matches(task)).isFalse();
        assertThat(automatic.matches(task)).isFalse();
    }

    private static AiScheduledTask schedule() {
        var task = new AiScheduledTask();
        task.setCreatedBy(7L);
        task.setTaskType("disk");
        return task;
    }
}
