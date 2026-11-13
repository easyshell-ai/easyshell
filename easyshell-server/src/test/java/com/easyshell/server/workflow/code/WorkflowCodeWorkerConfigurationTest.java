package com.easyshell.server.workflow.code;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

class WorkflowCodeWorkerConfigurationTest {
    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withUserConfiguration(WorkflowCodeWorkerConfiguration.class);

    @Test void disabledRuntimeStillSuppliesExactlyOneUnavailableBackend() {
        context.run(application -> {
            assertThat(application).hasNotFailed().hasSingleBean(CodeExecutionBackend.class);
            assertThat(application.getBean(CodeExecutionBackend.class).isAvailable()).isFalse();
        });
    }

    @Test void liteSuppliesExactlyOneBackendWithoutAnyMtlsSettings() {
        context.withPropertyValues("easyshell.workflow.code-worker.enabled=true",
                "easyshell.workflow.code-worker.backend=lite",
                "easyshell.workflow.code-worker.endpoint=http://easyshell-code-sandbox:8194",
                "easyshell.workflow.code-worker.api-key-file=/run/secrets/code-sandbox-key")
                .run(application -> {
                    assertThat(application).hasNotFailed().hasSingleBean(CodeExecutionBackend.class);
                    assertThat(application.getBean(CodeExecutionBackend.class).isAvailable()).isTrue();
                });
    }

    @Test void conflictingBackendsFailStartup() {
        context.withPropertyValues("easyshell.workflow.code-worker.backend=lite",
                "easyshell.workflow.code-worker.client-key-store=/trusted/client.p12")
                .run(application -> assertThat(application).hasFailed());
        context.withPropertyValues("easyshell.workflow.code-worker.backend=hardened",
                "easyshell.workflow.code-worker.api-key-file=/run/secrets/code-sandbox-key")
                .run(application -> assertThat(application).hasFailed());
    }

    @Test void unknownBackendFailsStartup() {
        context.withPropertyValues("easyshell.workflow.code-worker.backend=automatic")
                .run(application -> assertThat(application).hasFailed());
    }

    @Test void liteRejectsUnboundedConcurrencyOrQueue() {
        context.withPropertyValues("easyshell.workflow.code-worker.backend=lite",
                "easyshell.workflow.code-worker.concurrency=17")
                .run(application -> assertThat(application).hasFailed());
        context.withPropertyValues("easyshell.workflow.code-worker.backend=lite",
                "easyshell.workflow.code-worker.queue-capacity=0")
                .run(application -> assertThat(application).hasFailed());
    }
}
