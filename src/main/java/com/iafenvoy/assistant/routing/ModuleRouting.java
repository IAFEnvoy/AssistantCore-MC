package com.iafenvoy.assistant.routing;

import com.iafenvoy.assistant.AssistantException;
import com.iafenvoy.assistant.AssistantException.Reason;
import com.iafenvoy.assistant.action.ActionArguments;
import com.iafenvoy.assistant.action.AgentAction;
import com.iafenvoy.assistant.command.AgentCommand;
import com.iafenvoy.assistant.tool.ToolPriority;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

/**
 * One declaration supplies commands, local intent matching, model visibility and clarification actions.
 */
public record ModuleRouting<I extends AgentAction>(List<AgentCommand> commands, Optional<RoutingProfile<I>> semantic,
                                                   Optional<Shortcut<I>> shortcut, Selection selection,
                                                   Function<ActionArguments, I> buttonDecoder,
                                                   Optional<Function<String, I>> explicit, ToolPriority priority,
                                                   List<DirectiveRouting<I>> directives) {
    public ModuleRouting {
        commands = List.copyOf(commands);
        Objects.requireNonNull(semantic);
        Objects.requireNonNull(shortcut);
        Objects.requireNonNull(selection);
        Objects.requireNonNull(explicit);
        Objects.requireNonNull(priority);
        directives = List.copyOf(directives);
    }

    public ModuleRouting(List<AgentCommand> commands, Optional<RoutingProfile<I>> semantic, Optional<Shortcut<I>> shortcut,
                         Selection selection, Function<ActionArguments, I> buttonDecoder,
                         Optional<Function<String, I>> explicit, ToolPriority priority) {
        this(commands, semantic, shortcut, selection, buttonDecoder, explicit, priority, List.of());
    }

    public static <I extends AgentAction> ModuleRouting<I> defaults() {
        return new ModuleRouting<>(List.of(), Optional.empty(), Optional.empty(), Selection.NORMAL, _ -> {
            throw new AssistantException(Reason.UNSUPPORTED);
        }, Optional.empty(), ToolPriority.WORKFLOW);
    }

    public ModuleRouting<I> command(AgentCommand command) {
        List<AgentCommand> commands = new ArrayList<>(this.commands);
        commands.add(command);
        return new ModuleRouting<>(commands, this.semantic, this.shortcut, this.selection, this.buttonDecoder, this.explicit, this.priority, this.directives);
    }

    public ModuleRouting<I> semantic(RoutingProfile<I> semantic) {
        return new ModuleRouting<>(this.commands, Optional.of(semantic), this.shortcut, this.selection, this.buttonDecoder, this.explicit, this.priority, this.directives);
    }

    public ModuleRouting<I> shortcut(String labelKey, I input) {
        return new ModuleRouting<>(this.commands, this.semantic, Optional.of(new Shortcut<>(labelKey, input)), this.selection, this.buttonDecoder, this.explicit, this.priority, this.directives);
    }

    public ModuleRouting<I> structuredOnly() {
        return new ModuleRouting<>(this.commands, this.semantic, this.shortcut, Selection.STRUCTURED_ONLY, this.buttonDecoder, this.explicit, this.priority, this.directives);
    }

    /**
     * Keep the capability visible to the model, with a higher bar for interpreting the current request.
     */
    public ModuleRouting<I> explicitOnly() {
        return new ModuleRouting<>(this.commands, this.semantic, this.shortcut, Selection.EXPLICIT_ONLY, this.buttonDecoder, this.explicit, this.priority, this.directives);
    }

    public boolean modelSelectable() {
        return this.selection != Selection.STRUCTURED_ONLY;
    }

    public boolean semanticSelectable() {
        return this.selection == Selection.NORMAL;
    }

    public ModuleRouting<I> button(Function<ActionArguments, I> decoder) {
        return new ModuleRouting<>(this.commands, this.semantic, this.shortcut, this.selection, decoder, this.explicit, this.priority, this.directives);
    }

    /**
     * A conservative current-message parser can authorize an explicit-only workflow without an LLM.
     */
    public ModuleRouting<I> explicit(Function<String, I> parser) {
        return new ModuleRouting<>(this.commands, this.semantic, this.shortcut, this.selection, this.buttonDecoder, Optional.of(parser), this.priority, this.directives);
    }

    public ModuleRouting<I> priority(ToolPriority priority) {
        return new ModuleRouting<>(this.commands, this.semantic, this.shortcut, this.selection, this.buttonDecoder, this.explicit, priority, this.directives);
    }

    public ModuleRouting<I> directive(DirectiveRouting<I> directive) {
        List<DirectiveRouting<I>> bindings = new ArrayList<>(this.directives);
        bindings.add(directive);
        return new ModuleRouting<>(this.commands, this.semantic, this.shortcut, this.selection, this.buttonDecoder, this.explicit, this.priority, bindings);
    }

    public enum Selection {
        NORMAL, EXPLICIT_ONLY, STRUCTURED_ONLY
    }

    public record Shortcut<I>(String labelKey, I input) {
        public Shortcut {
            Objects.requireNonNull(labelKey);
            Objects.requireNonNull(input);
        }
    }
}
