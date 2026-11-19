package com.easyshell.server.workflow.code;

import com.easyshell.server.workflow.properties.WorkflowCodeWorkerProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(WorkflowCodeWorkerProperties.class)
public class WorkflowCodeWorkerConfiguration {
    @Bean(destroyMethod = "close")
    WorkflowCodeWorkerClient workflowCodeWorkerClient(WorkflowCodeWorkerProperties properties) {
        return new WorkflowCodeWorkerClient(properties);
    }
}
