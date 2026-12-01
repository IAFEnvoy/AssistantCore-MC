package com.iafenvoy.assistant.search;

import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Request-scoped provider selection; host configuration changes never alter an active request.
 */
public final class SelectingSearchProvider implements SearchProvider {
    private final Factory factory;
    private final Supplier<String> defaultBaseUrl;
    private final Set<SearchProvider> active = new HashSet<>();
    private boolean closed;

    public SelectingSearchProvider(Factory factory, Supplier<String> defaultBaseUrl) {
        this.factory = Objects.requireNonNull(factory);
        this.defaultBaseUrl = Objects.requireNonNull(defaultBaseUrl);
    }

    private SearchProvider open() throws SearchException {
        SearchProvider provider = Objects.requireNonNull(this.factory.create());
        synchronized (this) {
            if (this.closed) {
                provider.close();
                throw new SearchException("SEARCH_NOT_CONFIGURED");
            }
            this.active.add(provider);
        }
        return provider;
    }

    @Override
    public boolean configured() {
        try {
            SearchProvider provider = this.open();
            try (provider) {
                return provider.configured();
            } finally {
                this.release(provider);
            }
        } catch (SearchException | RuntimeException unavailable) {
            return false;
        }
    }

    @Override
    public String defaultBaseUrl() {
        return this.defaultBaseUrl.get();
    }

    @Override
    public Response search(Request request, Duration timeout) throws Exception {
        SearchProvider provider = this.open();
        try (provider) {
            return provider.search(request, timeout);
        } finally {
            this.release(provider);
        }
    }

    @Override
    public Page fetch(FetchRequest request, Duration timeout) throws Exception {
        SearchProvider provider = this.open();
        try (provider) {
            return provider.fetch(request, timeout);
        } finally {
            this.release(provider);
        }
    }

    private synchronized void release(SearchProvider provider) {
        this.active.remove(provider);
    }

    @Override
    public void close() {
        List<SearchProvider> providers;
        synchronized (this) {
            this.closed = true;
            providers = List.copyOf(this.active);
            this.active.clear();
        }
        providers.forEach(SearchProvider::close);
    }

    @FunctionalInterface
    public interface Factory {
        SearchProvider create() throws SearchException;
    }
}
