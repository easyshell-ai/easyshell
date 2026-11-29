package com.easyshell.server.ai.channel;

import lombok.extern.slf4j.Slf4j;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/** Bounded channel workers: saturation logs and drops instead of running LLM work on a caller. */
@Slf4j
public final class ChannelExecutors {
    private static final AtomicLong rejected = new AtomicLong();
    private ChannelExecutors() { }

    public static ThreadPoolExecutor messageExecutor(String threadName) {
        return new ThreadPoolExecutor(2, 4, 60, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(50),
                runnable -> {
                    Thread thread = new Thread(runnable, threadName);
                    thread.setDaemon(true);
                    return thread;
                },
                (runnable, executor) -> {
                    long count = rejected.incrementAndGet();
                    log.warn("Channel message queue saturated ({} rejections); dropping request", count);
                });
    }

    public static long rejectedCount() {
        return rejected.get();
    }
}
