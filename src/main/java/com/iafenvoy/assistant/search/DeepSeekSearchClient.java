package com.iafenvoy.assistant.search;

import com.iafenvoy.assistant.util.CodecIO;
import com.iafenvoy.assistant.util.HttpTransport;
import com.mojang.serialization.Codec;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeoutException;

/**
 * Explicit, worker-thread Search / Fetch calls over the shared bounded HTTP transport.
 */
public final class DeepSeekSearchClient implements SearchProvider {
    public static final String DEFAULT_BASE_URL = "https://api.deepseek.com/v1";
    private final HttpTransport http = new HttpTransport();
    private final SearchSettings settings;
    private final String key;

    public DeepSeekSearchClient(SearchSettings settings, String key) {
        this.settings = Objects.requireNonNull(settings);
        this.key = Objects.requireNonNull(key);
    }

    public DeepSeekSearchClient(String key) {
        this(new SearchSettings(DEFAULT_BASE_URL, 4194304), key);
    }

    @Override
    public boolean configured() {
        return !this.key.isBlank();
    }

    @Override
    public String defaultBaseUrl() {
        return DEFAULT_BASE_URL;
    }

    @Override
    public Response search(Request request, Duration timeout) throws SearchException, InterruptedException {
        return this.send(false, Request.CODEC, request, Response.CODEC, timeout);
    }

    @Override
    public Page fetch(FetchRequest request, Duration timeout) throws SearchException, InterruptedException {
        return this.send(true, FetchRequest.CODEC, request, Page.CODEC, timeout);
    }

    private <I, O> O send(boolean fetch, Codec<I> inputCodec, I input, Codec<O> outputCodec, Duration timeout)
            throws SearchException, InterruptedException {
        String body;
        try {
            body = CodecIO.encode(inputCodec, input);
        } catch (RuntimeException invalidRequest) {
            throw new SearchException("SEARCH_INVALID_REQUEST", invalidRequest);
        }
        if (!this.configured()) throw new SearchException("SEARCH_NOT_CONFIGURED");
        URI endpoint = fetch ? this.settings.fetchEndpoint() : this.settings.searchEndpoint();
        Map<String, String> headers = Map.of("Authorization", "Bearer " + this.key);
        int maxResponseBytes = this.settings.maxResponseBytes();
        HttpResponse<byte[]> response;
        try {
            response = this.http.postJson(endpoint, body, headers, timeout, maxResponseBytes);
        } catch (TimeoutException | HttpTimeoutException error) {
            throw new SearchException("SEARCH_TIMEOUT", error);
        } catch (IOException error) {
            throw new SearchException("SEARCH_UNAVAILABLE", error);
        }
        // Do not retry billable calls or send the API key to URLs returned in search results.
        if (response.statusCode() != 200) throw new SearchException(response.statusCode());
        try {
            return CodecIO.parse(outputCodec, new String(response.body(), StandardCharsets.UTF_8));
        } catch (RuntimeException invalidResponse) {
            throw new SearchException("SEARCH_INVALID_RESPONSE", invalidResponse);
        }
    }

    @Override
    public void close() {
        this.http.close();
    }
}
