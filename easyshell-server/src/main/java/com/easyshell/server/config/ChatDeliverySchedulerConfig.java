package com.easyshell.server.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * Bounded scheduler for post-run queue wakeups. It is intentionally separate from the
 * shared {@code taskScheduler}: delayed chat sends must not consume the scheduler used
 * by scheduled jobs and must be cancellable on shutdown.
 */
@Configuration
public class ChatDeliverySchedulerConfig {
    @Bean(name = "chatDeliveryTaskScheduler")
    public TaskScheduler chatDeliveryTaskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(2);
        scheduler.setThreadNamePrefix("chat-delivery-");
        scheduler.setWaitForTasksToCompleteOnShutdown(false);
        scheduler.setRemoveOnCancelPolicy(true);
        return scheduler;
    }
}
