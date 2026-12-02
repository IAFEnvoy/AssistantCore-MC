package com.iafenvoy.assistant.routing;

import com.iafenvoy.assistant.action.AgentAction;
import com.iafenvoy.assistant.registry.AssistantRegistries;
import com.mojang.serialization.MapCodec;
import net.minecraft.resources.Identifier;

import java.util.*;

/**
 * A module owns operation words and a typed argument parser; datapack grammar only composes those declarations.
 */
public record DirectiveRouting<I extends AgentAction>(DirectiveContract contract, Map<String, List<String>> words,
                                                       RoutingProfile.Arguments<I> arguments) {
    public DirectiveRouting {
        Objects.requireNonNull(contract);
        Objects.requireNonNull(arguments);
        Map<String, List<String>> copy = new LinkedHashMap<>();
        words.forEach((language, values) -> {
            if (!language.matches("[a-z]{2,3}") || values.stream().anyMatch(String::isBlank))
                throw new IllegalArgumentException("Invalid directive operation words");
            copy.put(language, List.copyOf(values));
        });
        words = Map.copyOf(copy);
    }

    public static <I extends AgentAction> DirectiveRouting<I> literal(I input, List<String> chinese, List<String> english) {
        return literal(input.id(), input, chinese, english);
    }

    public static <I extends AgentAction> DirectiveRouting<I> literal(Identifier operation, I input, List<String> chinese, List<String> english) {
        return new DirectiveRouting<>(new DirectiveContract(operation, Map.of(), List.of()),
                Map.of("zh", chinese, "en", english), _ -> input);
    }

    public static <I extends AgentAction> DirectiveRouting<I> query(MapCodec<I> codec, RoutingProfile.Arguments<I> parser,
                                                                   List<String> chinese, List<String> english) {
        return query(Objects.requireNonNull(AssistantRegistries.ACTION_TYPE.getKey(codec), "Unregistered directive action codec"),
                parser, chinese, english);
    }

    public static <I extends AgentAction> DirectiveRouting<I> query(Identifier operation, RoutingProfile.Arguments<I> parser,
                                                                   List<String> chinese, List<String> english) {
        return new DirectiveRouting<>(new DirectiveContract(operation,
                Map.of("query", new DirectiveContract.Field(true, Optional.empty(), Optional.empty())), List.of("$query")),
                Map.of("zh", chinese, "en", english), parser);
    }

    public Bound bind(Identifier moduleId, MapCodec<I> codec) {
        return new Bound(moduleId, this.contract, this.words, value -> {
            try {
                I input = this.arguments.parse(value);
                if (input == null) return null;
                I valid = AgentAction.validate(codec, input);
                if (!valid.id().equals(moduleId)) throw new IllegalArgumentException("Incorrect directive module ID");
                return valid;
            } catch (RuntimeException invalidArguments) {
                return null;
            }
        });
    }

    public record Bound(Identifier moduleId, DirectiveContract contract, Map<String, List<String>> words,
                        RoutingProfile.Arguments<AgentAction> arguments) {
        public AgentAction parse(Map<String, String> fields) {
            return this.contract.bind(fields).map(this.arguments::parse).orElse(null);
        }
    }
}
