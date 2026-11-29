package com.easyshell.server.ai.channel;

import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.netty.http.client.HttpClient;

import java.time.Duration;

/** Shared channel HTTP defaults: bounded connect/response time, no per-call client creation. */
public final class ChannelHttp {
    private ChannelHttp() { }

    private static final WebClient TEMPLATE = WebClient.builder()
            .clientConnector(new ReactorClientHttpConnector(HttpClient.create()
                    .responseTimeout(Duration.ofSeconds(30))
                    .option(io.netty.channel.ChannelOption.CONNECT_TIMEOUT_MILLIS, 5_000)))
            .build();

    public static WebClient create() {
        return TEMPLATE;
    }
}
