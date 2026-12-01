package com.iafenvoy.assistant.search;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.iafenvoy.assistant.AssistantException;
import com.iafenvoy.assistant.AssistantException.Reason;
import com.iafenvoy.assistant.model.ModelClient;
import com.iafenvoy.assistant.react.ReActContext;
import com.iafenvoy.assistant.react.ReActLoop;
import com.iafenvoy.assistant.react.ReActTool;
import com.iafenvoy.assistant.tool.ToolPriority;
import com.mojang.logging.LogUtils;
import com.mojang.serialization.Codec;
import com.mojang.serialization.MapCodec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import org.slf4j.Logger;

import java.util.*;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Search evidence, citation validation and bounded synthesis. The host supplies permissions, tools and failure policy.
 */
public final class SearchResearch {
    private static final Logger LOGGER = LogUtils.getLogger();

    private SearchResearch() {
    }

    public static Result nativeAnswer(NativeRequest request, Runnable guard) throws Exception {
        guard.run();
        ModelClient.Reply reply = request.complete();
        guard.run();
        if (reply.value().isBlank()) throw new AssistantException(Reason.MODEL_INVALID);
        List<SearchObservation.Source> sources = new ArrayList<>();
        for (ModelClient.WebSource source : reply.sources())
            sources.add(new SearchObservation.Source(sources.size() + 1, source.title(), source.url(), source.snippet()));
        return new Result(reply.value(), sources, false);
    }

    public static <F> Result answer(ReActContext.Execution execution, String instruction, String question,
                                     Access access, Runnable guard, F iterationLimit,
                                     Function<RuntimeException, F> recoverableFailure, Predicate<F> stopAfterFailure) throws Exception {
        Map<String, SearchObservation.Source> sources = new LinkedHashMap<>();
        ReActTool<SearchProvider.Request, SearchObservation> search = new ReActTool<>("web.search",
                "Search the web; use first, prefer snippets.", Search.CODEC, Search.SCHEMA,
                input -> input.query().strip().toLowerCase(Locale.ROOT), input -> {
            SearchProvider.Response response = access.search(input);
            List<SearchObservation.Source> page = new ArrayList<>();
            for (SearchProvider.Result result : response.results()) {
                SearchObservation.Source source = sources.computeIfAbsent(result.url(), url -> new SearchObservation.Source(sources.size() + 1,
                        excerpt(result.title(), 200), url, excerpt(result.summary().isBlank() ? result.snippet() : result.summary(), 700)));
                page.add(source);
            }
            return new SearchObservation("search", input.query(), page, "", true);
        }).withPriority(ToolPriority.PAID);
        ReActTool<SearchProvider.FetchRequest, SearchObservation> fetch = new ReActTool<>("web.fetch",
                "Fetch missing evidence from an exact URL already observed.", SearchProvider.FetchRequest.MAP_CODEC, Fetch.SCHEMA,
                SearchProvider.FetchRequest::url, input -> {
            SearchObservation.Source source = sources.get(input.url());
            if (source == null) throw new AssistantException(Reason.NOT_AUTHORIZED);
            SearchProvider.Page page = access.fetch(input);
            String content = clip(page.content(), 5000);
            return new SearchObservation("fetch", input.url(), List.of(source), content, content.length() < page.content().length());
        }).withPriority(ToolPriority.PAID);
        ReActContext<SearchObservation> loop = new ReActContext<>(execution, instruction, question,
                SearchObservation.CODEC, List.of(search, fetch), guard, 15000);
        return ReActLoop.run(loop, Answer.CODEC, Answer.SCHEMA, iterationLimit, recoverableFailure, stopAfterFailure, answer -> {
            if (loop.observations().isEmpty() || answer.text().isBlank())
                throw new AssistantException(Reason.MODEL_INVALID);
            List<SearchObservation.Source> cited = new ArrayList<>();
            for (int id : new LinkedHashSet<>(answer.sources()))
                cited.add(sources.values().stream().filter(value -> value.id() == id).findFirst()
                        .orElseThrow(() -> new AssistantException(Reason.MODEL_INVALID)));
            return new Result(answer.text(), cited, false);
        }, reason -> {
            // Return evidence already paid for, without an extra call outside the configured round limit.
            LOGGER.warn("Web search synthesis incomplete: reason={}, iterations={}, modelCalls={}, sources={}, remainingMillis={}",
                    reason, loop.iterations(), execution.modelCalls(), sources.size(), execution.remainingMillis());
            return new Result("", List.copyOf(sources.values()), true);
        });
    }

    public record Result(String answer, List<SearchObservation.Source> sources, boolean incomplete) {
        public Result {
            sources = List.copyOf(sources);
        }
    }

    public interface Access {
        SearchProvider.Response search(SearchProvider.Request request) throws Exception;

        SearchProvider.Page fetch(SearchProvider.FetchRequest request) throws Exception;
    }

    @FunctionalInterface
    public interface NativeRequest {
        ModelClient.Reply complete() throws Exception;
    }

    private static final class Search {
        static final MapCodec<SearchProvider.Request> CODEC = Codec.STRING.fieldOf("query")
                .xmap(query -> new SearchProvider.Request(query, 5, false), SearchProvider.Request::query);
        static final JsonObject SCHEMA = JsonParser.parseString("""
                {"type":"object","properties":{"query":{"type":"string","description":"Short targeted query, at most 128 Unicode code points."}},"required":["query"],"additionalProperties":false}
                """).getAsJsonObject();
    }

    private static final class Fetch {
        static final JsonObject SCHEMA = JsonParser.parseString("""
                {"type":"object","properties":{"url":{"type":"string"}},"required":["url"],"additionalProperties":false}
                """).getAsJsonObject();
    }

    private record Answer(String text, List<Integer> sources) {
        static final MapCodec<Answer> CODEC = RecordCodecBuilder.mapCodec(i -> i.group(
                Codec.STRING.fieldOf("text").forGetter(Answer::text),
                Codec.intRange(0, Integer.MAX_VALUE).listOf().fieldOf("sources").forGetter(Answer::sources)
        ).apply(i, Answer::new));
        static final JsonObject SCHEMA = JsonParser.parseString("""
                {"type":"object","properties":{"text":{"type":"string"},"sources":{"type":"array","items":{"type":"integer","minimum":0}}},"required":["text","sources"],"additionalProperties":false}
                """).getAsJsonObject();

        private Answer {
            sources = List.copyOf(sources);
        }
    }

    private static String excerpt(String text, int max) {
        String compact = text.replaceAll("\\s+", " ").strip();
        String clipped = clip(compact, max);
        return clipped.length() < compact.length() ? clip(compact, max - 1) + "…" : clipped;
    }

    private static String clip(String text, int max) {
        int count = text.codePointCount(0, text.length());
        return count <= max ? text : text.substring(0, text.offsetByCodePoints(0, max));
    }
}
