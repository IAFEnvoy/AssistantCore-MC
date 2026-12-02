package com.iafenvoy.assistant.routing;

import com.iafenvoy.assistant.action.AgentAction;
import net.minecraft.resources.Identifier;

import java.util.*;

/**
 * Immutable grammar overlay. Only enabled module contracts can accept a complete parse.
 */
final class DirectiveIndex {
    private final List<DirectiveRouting.Bound> bindings;
    private final Map<String, DirectiveGrammar> grammars;

    DirectiveIndex(List<DirectiveRouting.Bound> bindings, Map<String, DirectiveGrammar> grammars) {
        this.bindings = List.copyOf(bindings);
        Map<String, DirectiveGrammar> compiled = new HashMap<>();
        grammars.forEach((language, grammar) -> {
            Map<Identifier, List<String>> words = new LinkedHashMap<>();
            for (DirectiveRouting.Bound binding : bindings)
                words.computeIfAbsent(binding.contract().operation(), _ -> new ArrayList<>())
                        .addAll(binding.words().getOrDefault(language, List.of()));
            compiled.put(language, grammar.withOperationWords(words));
        });
        this.grammars = Map.copyOf(compiled);
    }

    Match match(SemanticRouter.Context context, String text, String language) {
        DirectiveGrammar grammar = this.grammars.get(language);
        if (grammar == null || this.bindings.isEmpty()) return new Match(null, false, "GRAMMAR_NO_MATCH");
        List<DirectiveRouting.Bound> allowed = this.bindings.stream().filter(binding -> context.available(binding.moduleId())).toList();
        if (allowed.isEmpty()) return new Match(null, false, "GRAMMAR_NO_MATCH");
        DirectiveGrammar.Parse parsed = grammar.parse(text, context::resolveRoutingField,
                fields -> allowed.stream().anyMatch(binding -> binding.contract().bind(fields).isPresent()));
        if (parsed.status() == DirectiveGrammar.ParseStatus.AMBIGUOUS || parsed.status() == DirectiveGrammar.ParseStatus.LIMIT)
            return new Match(null, true, "GRAMMAR_" + parsed.status().name());
        if (parsed.status() != DirectiveGrammar.ParseStatus.MATCH) return new Match(null, false, "GRAMMAR_NO_MATCH");
        Set<AgentAction> actions = new LinkedHashSet<>();
        for (DirectiveRouting.Bound binding : allowed) {
            AgentAction action = binding.parse(parsed.fields());
            if (action != null) actions.add(action);
        }
        if (actions.size() != 1) return new Match(null, true, actions.isEmpty() ? "GRAMMAR_INVALID_ARGUMENTS" : "GRAMMAR_AMBIGUOUS");
        return new Match(actions.iterator().next(), false, "GRAMMAR_MATCH");
    }

    record Match(AgentAction action, boolean blocked, String reason) {
    }
}
