package com.iafenvoy.assistant.routing;

import com.iafenvoy.assistant.action.AgentAction;
import com.iafenvoy.assistant.chat.ConversationMode;
import com.mojang.logging.LogUtils;
import net.minecraft.resources.Identifier;
import org.slf4j.Logger;

import java.io.InputStream;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Supplier;

/**
 * A lightweight optional accelerator; uncertain requests keep the single-call LLM fallback.
 */
public final class SemanticRouter implements AutoCloseable {
    private static final Logger LOGGER = LogUtils.getLogger();

    public record Attempt(RouteDecision decision, List<ModelRoute.Candidate> hints, String reason) {
        public static Attempt fallback(String reason) {
            return new Attempt(null, List.of(), reason);
        }
    }

    private final RouteCache<UUID> cache;
    private final Supplier<SemanticSettings> settings;
    private final Supplier<InputStream> lexicon;
    private final Map<String, LongAdder> counters = new ConcurrentHashMap<>();
    private final AtomicBoolean started = new AtomicBoolean(), closed = new AtomicBoolean();
    private volatile String state = "NOT_STARTED";
    private volatile long lastMicros;
    private volatile RoutingDiagnostics.Match lastMatch;
    private final AtomicLong totalMicros = new AtomicLong(), maxMicros = new AtomicLong();
    private volatile Snapshot snapshot;
    private Map<String, RoutingProfile.Bound> profiles = Map.of();
    private List<DirectiveRouting.Bound> directives = List.of();
    private RoutingLexicon.Vocabulary vocabulary = new RoutingLexicon.Vocabulary(Map.of(), Map.of());
    private Map<String, DirectiveGrammar> grammars = Map.of();
    private SemanticSettings loadedSettings;
    private long revision;

    private record Snapshot(SemanticIndex index, DirectiveIndex directives, long revision) {
    }

    public SemanticRouter(Supplier<SemanticSettings> settings) {
        this(settings, null);
    }

    public SemanticRouter(Supplier<SemanticSettings> settings, Supplier<InputStream> lexicon) {
        this.settings = settings;
        this.lexicon = lexicon;
        this.cache = new RouteCache<>(() -> {
            SemanticSettings config = this.settings.get();
            return new RouteCache.Limits(config.cacheEntries(), config.entriesPerPlayer(), config.cacheSeconds());
        });
    }

    public synchronized void start(Collection<RoutingProfile.Bound> registrations) {
        this.start(registrations, List.of());
    }

    public synchronized void start(Collection<RoutingProfile.Bound> registrations, List<DirectiveRouting.Bound> directives) {
        if (!this.started.compareAndSet(false, true)) throw new IllegalStateException("Routing already started");
        if (this.closed.get()) return;
        Map<String, RoutingProfile.Bound> registered = new LinkedHashMap<>();
        registrations.forEach(profile -> registered.put(profile.moduleId().toString(), profile));
        this.profiles = Map.copyOf(registered);
        this.directives = List.copyOf(directives);
        if (this.settings.get().mode() == SemanticSettings.Mode.OFF) {
            this.rebuild();
            return;
        }
        if (this.lexicon != null) try (InputStream stream = this.lexicon.get()) {
            this.vocabulary = new RoutingLexicon.Vocabulary(SemanticIndex.readLexicon(stream), Map.of());
        } catch (Exception error) {
            this.state = "UNAVAILABLE";
            LOGGER.warn("Lexical routing unavailable; retaining LLM fallback", error);
            return;
        }
        this.rebuild();
    }

    /**
     * Publish only resources from a successful host reload. Index and grammar change together for worker readers.
     */
    public synchronized void reload(RoutingLexicon.Vocabulary vocabulary, Map<String, DirectiveGrammar> grammars) {
        if (this.closed.get()) return;
        if (this.vocabulary.equals(vocabulary) && this.grammars.equals(grammars)
                && Objects.equals(this.loadedSettings, this.settings.get())) return;
        this.vocabulary = Objects.requireNonNull(vocabulary);
        this.grammars = Map.copyOf(grammars);
        if (this.started.get()) this.rebuild();
    }

    private void rebuild() {
        SemanticSettings config = this.settings.get();
        if (config.mode() == SemanticSettings.Mode.OFF) {
            this.loadedSettings = config;
            this.snapshot = null;
            this.state = "OFF";
            return;
        }
        this.state = "LOADING";
        try {
            SemanticIndex index = new SemanticIndex(this.profiles.values(), config, this.vocabulary);
            DirectiveIndex directives = new DirectiveIndex(this.directives, this.grammars);
            this.snapshot = new Snapshot(index, directives, ++this.revision);
            this.loadedSettings = config;
            this.lastMatch = null;
            this.state = "READY";
            LOGGER.info("Local routing ready: {} examples, {} directive bindings, mode {}", index.size(), this.directives.size(), config.mode());
        } catch (Exception error) {
            this.loadedSettings = null;
            this.state = this.snapshot == null ? "UNAVAILABLE" : "READY";
            LOGGER.warn("Local routing reload failed; retaining the previous snapshot and LLM fallback", error);
        }
    }

    public Attempt match(Context context, String raw) throws Exception {
        long start = System.nanoTime();
        try {
            Attempt attempt = this.attempt(context, raw);
            this.counters.computeIfAbsent(attempt.reason(), ignored -> new LongAdder()).increment();
            return attempt;
        } finally {
            long micros = TimeUnit.NANOSECONDS.toMicros(System.nanoTime() - start);
            this.lastMicros = micros;
            this.totalMicros.addAndGet(micros);
            this.maxMicros.accumulateAndGet(micros, Math::max);
        }
    }

    private Attempt attempt(Context context, String raw) throws Exception {
        context.ensureMemoryCurrent();
        if (this.settings.get().mode() == SemanticSettings.Mode.OFF) return Attempt.fallback("OFF");
        Snapshot current = this.snapshot;
        if (current == null || this.closed.get()) return Attempt.fallback("NOT_READY");
        String language = context.language().split("_", 2)[0], text = LexicalIndex.normalize(raw);
        String rejected = this.guard(text, language);
        if (rejected != null) return Attempt.fallback(rejected);
        DirectiveIndex.Match directive = current.directives().match(context, text, language);
        context.ensureMemoryCurrent();
        if (directive.action() != null) {
            this.lastMatch = new RoutingDiagnostics.Match(directive.action().id().toString(), language, 1, 1, 1, directive.reason());
            if (this.settings.get().mode() == SemanticSettings.Mode.SHADOW) {
                this.counters.computeIfAbsent("SHADOW_" + directive.reason(), _ -> new LongAdder()).increment();
                return Attempt.fallback("SHADOW");
            }
            return new Attempt(new RouteDecision(directive.action(), RouteSource.SEMANTIC), List.of(), directive.reason());
        }
        if (directive.blocked()) {
            if (this.settings.get().mode() == SemanticSettings.Mode.SHADOW) {
                this.counters.computeIfAbsent("SHADOW_" + directive.reason(), _ -> new LongAdder()).increment();
                return Attempt.fallback("SHADOW");
            }
            return new Attempt(null, hints(current.index().search(text, language, context::available)), directive.reason());
        }
        RouteCache.Key<UUID> key = this.key(context, language, text, current.revision());
        String cached = key == null ? null : this.cache.get(key);
        if (cached != null && this.settings.get().mode() == SemanticSettings.Mode.ENFORCE) {
            RoutingProfile.Bound profile = this.profiles.get(cached);
            AgentAction input = profile == null || !profile.direct() || !context.available(profile.moduleId()) ? null : profile.arguments().parse(text);
            if (input != null)
                return new Attempt(new RouteDecision(input, RouteSource.ROUTE_CACHE), List.of(), "CACHE_HIT");
        }
        LexicalIndex.Ranking<RoutingProfile.Bound> ranking = current.index().search(text, language, context::available);
        context.ensureMemoryCurrent();
        LexicalIndex.Match<RoutingProfile.Bound> best = ranking.first();
        if (best == null) return Attempt.fallback("NO_CANDIDATE");
        List<ModelRoute.Candidate> hints = hints(ranking);
        SemanticSettings.Threshold threshold = this.settings.get().threshold(best.value().moduleId().toString(), language, context.freeChatAllowed());
        IntentRouter.Decision<AgentAction> local = IntentRouter.decide(ranking, text,
                new IntentRouter.Threshold(threshold.score(), threshold.margin(), this.settings.get().minCoverage()),
                false, RoutingProfile.Bound::direct, (profile, request) -> profile.arguments().parse(request));
        AgentAction input = local.action();
        String reason = local.reason().name();
        this.lastMatch = new RoutingDiagnostics.Match(best.value().moduleId().toString(), language, best.score(), ranking.margin(), best.coverage(), reason);
        if (this.settings.get().mode() == SemanticSettings.Mode.SHADOW) {
            // Shadow mode records local decisions without changing routing or supplying candidate hints.
            this.counters.computeIfAbsent("SHADOW_" + reason, ignored -> new LongAdder()).increment();
            return Attempt.fallback("SHADOW");
        }
        return new Attempt(input == null ? null : new RouteDecision(input, RouteSource.SEMANTIC), hints, reason);
    }

    /**
     * Remember only a validated successful, independently parsed read intent, never model parameters.
     */
    public void remember(Context context, RouteDecision decision, String raw) throws Exception {
        Snapshot current = this.snapshot;
        if (this.settings.get().mode() != SemanticSettings.Mode.ENFORCE || this.closed.get() || current == null || decision.source() != RouteSource.LLM)
            return;
        RoutingProfile.Bound profile = this.profiles.get(decision.moduleId());
        if (profile == null || !profile.direct() || !context.available(profile.moduleId())) return;
        String language = context.language().split("_", 2)[0], text = LexicalIndex.normalize(raw);
        if (this.guard(text, language) != null) return;
        // A grammar conflict or a more specific typed parse must never become a looser lexical cache entry.
        DirectiveIndex.Match directive = current.directives().match(context, text, language);
        if (directive.action() != null || directive.blocked()) return;
        AgentAction parsed = profile.arguments().parse(text);
        if (parsed == null || !parsed.equals(decision.input())) return;
        // Unknown or unmatched topic content must not be turned into an exact intent shortcut.
        LexicalIndex.Ranking<RoutingProfile.Bound> ranking = current.index().search(text, language, context::available);
        if (ranking.writeRequest() || !ranking.hasTopic() || ranking.matches().stream().noneMatch(match -> match.value().moduleId().toString().equals(decision.moduleId())
                && match.topicsCovered() && match.coverage() + 1e-9 >= this.settings.get().minCoverage()))
            return;
        RouteCache.Key<UUID> key = this.key(context, language, text, current.revision());
        if (key != null) context.withHistory(() -> {
            if (this.snapshot == current) this.cache.put(key, decision.moduleId());
            return null;
        });
    }

    private static List<ModelRoute.Candidate> hints(LexicalIndex.Ranking<RoutingProfile.Bound> ranking) {
        return ranking.matches().stream().limit(3)
                .map(match -> new ModelRoute.Candidate(match.value().moduleId().toString(), match.score())).toList();
    }

    private RouteCache.Key<UUID> key(Context context, String language, String text, long revision) throws Exception {
        RouteCache.Scope<UUID> scope = context.withHistory(() -> this.cache.scope(context.player(), context.incarnation(), context.memoryEpoch()));
        // A reloaded prompt must not reuse or be repopulated by decisions from the previous revision.
        // Mode and routing configuration changes must not reuse a decision made with another threshold.
        return scope == null ? null : this.cache.key(scope, language, context.promptRevision() + "\n"
                + context.mode() + ":" + this.settings.get().hashCode() + ":" + revision + "\n" + text);
    }

    private String guard(String text, String language) {
        SemanticSettings config = this.settings.get();
        IntentRouter.Reason reason = IntentRouter.guard(text, language, config.languages(), config.maxCharacters());
        return reason == null ? null : reason.name();
    }

    public void clear(UUID player) {
        this.cache.clear(player);
    }

    public RoutingDiagnostics diagnostics() {
        Snapshot current = this.snapshot;
        Map<String, Long> counts = new LinkedHashMap<>();
        this.counters.forEach((key, count) -> counts.put(key, count.sum()));
        return new RoutingDiagnostics(SemanticSettings.ALGORITHM, this.settings.get().mode().name(), this.state,
                current == null ? 0 : current.index().size(), this.cache.size(), Map.copyOf(counts),
                Optional.ofNullable(this.lastMatch), this.lastMicros, this.totalMicros.get(), this.maxMicros.get());
    }

    public interface Context {
        UUID player();

        long incarnation();

        long memoryEpoch();

        String language();

        String promptRevision();

        ConversationMode mode();

        boolean freeChatAllowed();

        boolean available(Identifier id);

        void ensureMemoryCurrent();

        /**
         * Resolve only local field syntax here; hosts can validate registry references against their own state.
         */
        default List<String> resolveRoutingField(String type, String text) {
            return switch (type) {
                case "text" -> text.isBlank() ? List.of() : List.of(text);
                case "identifier" -> Identifier.tryParse(text) == null ? List.of() : List.of(text);
                case "integer" -> text.matches("[0-9]{1,9}") ? List.of(text) : List.of();
                default -> List.of();
            };
        }

        /**
         * Run under the history transaction after checking current authority; return null when history is disabled.
         */
        <T> T withHistory(Supplier<T> work);
    }

    @Override
    public synchronized void close() {
        if (!this.closed.compareAndSet(false, true)) return;
        this.snapshot = null;
        this.profiles = Map.of();
        this.directives = List.of();
        this.grammars = Map.of();
        this.state = "CLOSED";
        this.cache.close();
    }
}
