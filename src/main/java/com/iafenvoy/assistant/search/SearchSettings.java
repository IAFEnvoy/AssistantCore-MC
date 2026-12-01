package com.iafenvoy.assistant.search;

import java.net.URI;

/**
 * An immutable connection snapshot; the host supplies configuration and credentials separately.
 */
public record SearchSettings(String baseUrl, int maxResponseBytes) {
    public SearchSettings {
        endpoint(baseUrl, "search");
        if (maxResponseBytes <= 0) throw new IllegalArgumentException("A positive response size limit is required");
    }

    public URI searchEndpoint() {
        return endpoint(this.baseUrl, "search");
    }

    public URI fetchEndpoint() {
        return endpoint(this.baseUrl, "fetch");
    }

    private static URI endpoint(String baseUrl, String operation) {
        URI uri = URI.create(baseUrl);
        String host = uri.getHost();
        boolean loopback = "localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host) || "[::1]".equals(host);
        if (host == null || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null
                || !("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()) && loopback)
                || uri.getPort() < -1 || uri.getPort() == 0 || uri.getPort() > 65535)
            throw new IllegalArgumentException("A fixed HTTPS search baseUrl or loopback HTTP endpoint is required");
        return URI.create(baseUrl.replaceAll("/+$", "") + "/tools/" + operation);
    }
}
