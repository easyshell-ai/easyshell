package com.easyshell.server.ai.team.model;

import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.http.client.reactive.JdkClientHttpConnector;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.web.client.RestClient;
import org.springframework.web.reactive.function.client.WebClient;

import java.net.http.HttpClient;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** No Spring registration. Only the resolver may consult current credential storage. */
public final class DefaultFixedModelFactory implements FixedModelFactory {
    private final CredentialResolver credentials;
    public DefaultFixedModelFactory(CredentialResolver credentials) { this.credentials = Objects.requireNonNull(credentials); }

    @Override public ChatModel create(FixedModelConfiguration c) {
        FixedModelConfigurationDigest.requireValid(c);
        // Both sync and stream transports use the snapshot, without redirecting bearer credentials.
        var client = HttpClient.newBuilder().connectTimeout(c.connectTimeout()).followRedirects(HttpClient.Redirect.NEVER).build();
        var sync = new JdkClientHttpRequestFactory(client);
        sync.setReadTimeout(c.readTimeout());
        var stream = new JdkClientHttpConnector(client);
        stream.setReadTimeout(c.readTimeout());
        String secret = credentials.resolveExact(c.credential());
        if (secret == null || secret.isBlank()) throw new IllegalStateException("Credential unavailable");
        var api = OpenAiApi.builder().baseUrl(c.baseUrl()).completionsPath(c.chatCompletionsPath()).apiKey(secret)
                .restClientBuilder(RestClient.builder().requestFactory(sync))
                .webClientBuilder(WebClient.builder().clientConnector(stream)).build();
        var options = OpenAiChatOptions.builder().model(c.model()).temperature(c.temperature()).topP(c.topP())
                .maxTokens(c.maxOutputTokens()).toolCallbacks(List.of()).toolNames(Set.of()).internalToolExecutionEnabled(false).build();
        // No application retry operator on stream; one synchronous Spring Retry attempt.
        // JDK transport internals (e.g. connection establishment/HTTP2) are not an exactly-once guarantee.
        return OpenAiChatModel.builder().openAiApi(api).defaultOptions(options)
                .retryTemplate(RetryTemplate.builder().maxAttempts(1).build()).build();
    }
}
