package com.iafenvoy.assistant.search;

import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Every player-attributed request is accounted for even if its workflow is later cancelled or revoked.
 */
public final class SearchGateway implements AutoCloseable {
    private final SearchProvider provider;
    private volatile UsageListener listener = (player, operation) -> usage -> {
    };

    public SearchGateway(SearchProvider provider) {
        this.provider = Objects.requireNonNull(provider);
    }

    public void onUsage(UsageListener listener) {
        this.listener = Objects.requireNonNull(listener);
    }

    public SearchProvider.Response search(UUID player, SearchProvider.Request request, Duration timeout) throws Exception {
        return this.call(player, Operation.SEARCH, () -> this.provider.search(request, timeout), response -> !response.results().isEmpty());
    }

    public SearchProvider.Page fetch(UUID player, SearchProvider.FetchRequest request, Duration timeout) throws Exception {
        return this.call(player, Operation.FETCH, () -> this.provider.fetch(request, timeout), page -> !page.content().isBlank());
    }

    private <T> T call(UUID player, Operation operation, Callable<T> request, Predicate<T> billableResult) throws Exception {
        Objects.requireNonNull(player);
        Consumer<Usage> completed = Objects.requireNonNull(this.listener.begin(player, operation));
        boolean successful = false, billable = false, unknown = false;
        try {
            T result = request.call();
            successful = true;
            billable = billableResult.test(result);
            return result;
        } catch (SearchException error) {
            unknown = switch (error.code()) {
                case "SEARCH_TIMEOUT", "SEARCH_UNAVAILABLE", "SEARCH_INVALID_RESPONSE" -> true;
                default -> false;
            };
            throw error;
        } catch (Exception error) {
            unknown = true;
            throw error;
        } finally {
            completed.accept(new Usage(operation, successful, billable, unknown, System.currentTimeMillis()));
        }
    }

    public enum Operation {
        SEARCH, FETCH
    }

    /**
     * One attempted request. Unknown calls may still have been billed; no price or monetary amount is inferred here.
     */
    public record Usage(Operation operation, boolean successful, boolean billable, boolean unknown, long time) {
    }

    @FunctionalInterface
    public interface UsageListener {
        /**
         * Called before I/O so the host can snapshot its pricing. The returned observer receives the final usage once.
         */
        Consumer<Usage> begin(UUID player, Operation operation);
    }

    @Override
    public void close() {
        this.provider.close();
    }
}
