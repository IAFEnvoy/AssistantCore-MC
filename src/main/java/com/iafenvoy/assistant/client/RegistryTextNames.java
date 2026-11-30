package com.iafenvoy.assistant.client;

import com.iafenvoy.assistant.text.TextAnnotations.Candidate;
import com.iafenvoy.assistant.text.TextAnnotator;
import net.minecraft.core.Registry;
import net.minecraft.locale.Language;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.TagKey;
import net.neoforged.neoforge.common.Tags;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * Builds a client-language name source for a registry selected by the caller.
 */
public final class RegistryTextNames {
    private RegistryTextNames() {
    }

    public static <T> List<TextAnnotator.Name> collect(Registry<T> registry, Language language,
                                                       Predicate<T> include, Function<T, String> translationKey) {
        return registry.stream().filter(include).map(value -> {
            String key = translationKey.apply(value);
            return translated(language, registry.key().identifier(), registry.getKey(value), false, key).orElse(null);
        }).filter(Objects::nonNull).toList();
    }

    public static <T> List<TextAnnotator.Name> collect(Registry<T> registry, Language language,
                                                       BiFunction<Identifier, T, Stream<String>> translationKeys) {
        return registry.listElements().flatMap(entry -> {
            Identifier id = entry.key().identifier();
            return translationKeys.apply(id, entry.value()).flatMap(key ->
                    translated(language, registry.key().identifier(), id, false, key).stream());
        }).toList();
    }

    public static <T> List<TextAnnotator.Name> collectTags(Registry<T> registry, Language language) {
        return registry.getTags().filter(set -> set.size() > 0).flatMap(set -> {
            TagKey<T> tag = set.key();
            return translated(language, registry.key().identifier(), tag.location(), true, Tags.getTagTranslationKey(tag)).stream();
        }).toList();
    }

    public static Optional<TextAnnotator.Name> translated(Language language, Identifier registry, Identifier id, boolean tag, String key) {
        if (!language.has(key)) return Optional.empty();
        String name = language.getOrDefault(key);
        if (name.isBlank() || name.equals(key)) return Optional.empty();
        return Optional.of(new TextAnnotator.Name(name, new Candidate(registry, id, tag, Optional.of(key))));
    }
}
