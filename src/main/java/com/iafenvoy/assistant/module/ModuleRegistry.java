package com.iafenvoy.assistant.module;

import com.iafenvoy.assistant.AgentResult;
import com.iafenvoy.assistant.AssistantException.Reason;
import com.iafenvoy.assistant.AssistantException;
import com.iafenvoy.assistant.action.ActionArguments;
import com.iafenvoy.assistant.action.AgentAction;
import com.iafenvoy.assistant.command.CommandRegistry;
import com.iafenvoy.assistant.registry.AssistantRegistries;
import com.iafenvoy.assistant.registry.ModuleScope;
import com.iafenvoy.assistant.registry.ScopedRegistry;
import com.iafenvoy.assistant.routing.DirectiveRouting;
import com.iafenvoy.assistant.routing.ModelRoute;
import com.iafenvoy.assistant.routing.ModuleRouting;
import com.iafenvoy.assistant.routing.RoutingProfile;
import com.iafenvoy.assistant.tool.ToolRegistry;
import com.mojang.serialization.Codec;
import com.mojang.serialization.MapCodec;
import net.minecraft.resources.Identifier;

import java.util.*;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * The startup registry is the single source of module authority and all routing entry points.
 */
public final class ModuleRegistry<C, R> {
    private final ToolRegistry<C> tools;
    private final CommandRegistry commands;
    private final Map<Identifier, Entry<?, C, R>> modules = new LinkedHashMap<>();
    private final ScopedRegistry<Identifier, AgentModule<?, C, R>> variants = new ScopedRegistry<>((previous, next) -> previous.inputCodec() == next.inputCodec());
    private final Map<Identifier, RoutingProfile.Bound> profiles = new LinkedHashMap<>();
    private final List<DirectiveRouting.Bound> directives = new ArrayList<>();
    private boolean frozen;

    public ModuleRegistry(ToolRegistry<C> tools, String commandNamespace) {
        this.tools = tools;
        this.commands = new CommandRegistry(commandNamespace);
    }

    public synchronized <I extends AgentAction> void register(AgentModule<I, C, R> module) {
        this.register(null, module);
    }

    public synchronized <I extends AgentAction> void register(Identifier owner, AgentModule<I, C, R> module) {
        this.registerScoped(ModuleScope.of(owner), module);
    }

    public synchronized <I extends AgentAction> void registerGroup(ModuleScope.Group scope, AgentModule<I, C, R> module) {
        this.registerScoped(scope, module);
    }

    private <I extends AgentAction> void registerScoped(ModuleScope scope, AgentModule<I, C, R> module) {
        this.checkMutable();
        AgentModule.Descriptor descriptor = module.descriptor();
        Identifier id = descriptor.id();
        if (this.modules.containsKey(id)) {
            Entry<?, C, R> previous = this.modules.get(id);
            if (!(scope instanceof ModuleScope.Definition)
                    || this.variants.hasScopes(id, value -> !(value instanceof ModuleScope.Definition))
                    || this.variants.get(scope, id) != null
                    || previous.module().inputCodec() != module.inputCodec()
                    || previous.module().getClass() != module.getClass()
                    || !previous.module().descriptor().tools().equals(descriptor.tools())
                    || !previous.module().descriptor().optionalTools().equals(descriptor.optionalTools())
                    || descriptor.version() != previous.module().descriptor().version()
                    || descriptor.interactive() != previous.module().descriptor().interactive()
                    || descriptor.event() != previous.module().descriptor().event()
                    || !module.tools().stream().map(ToolRegistry.Tool::id).collect(Collectors.toSet()).equals(descriptor.tools())
                    || previous.readOnly() != (descriptor.interactive() && descriptor.policy().writeSteps() == 0
                    && module.tools().stream().noneMatch(ToolRegistry.Tool::write)))
                throw new IllegalArgumentException("Conflicting workflow variant " + id + " for " + scope);
            this.tools.registerScoped(scope, module.tools());
            this.variants.register(scope, Map.of(id, module));
            return;
        }
        if (this.profiles.containsKey(id))
            throw new IllegalArgumentException("Duplicate module " + id);
        if (AssistantRegistries.ACTION_TYPE.getValue(id) != module.inputCodec())
            throw new IllegalArgumentException("Module input type must be registered under its descriptor ID");
        List<ToolRegistry.Tool<?, ?, C>> operations = List.copyOf(module.tools());
        if (!operations.stream().map(ToolRegistry.Tool::id).collect(Collectors.toSet()).equals(descriptor.tools()))
            throw new IllegalArgumentException("Module tool list does not match its descriptor");
        ModuleRouting<I> routing = module.routing();
        if (!descriptor.interactive() && (!routing.commands().isEmpty() || routing.semantic().isPresent() || routing.shortcut().isPresent() || routing.explicit().isPresent() || !routing.directives().isEmpty()))
            throw new IllegalArgumentException("Event-only modules cannot declare interactive entry points");
        // Explicit commands can authorize operations that remain absent from all automatic model routes.
        this.commands.validate(routing.commands());
        boolean readOnly = descriptor.interactive() && descriptor.policy().writeSteps() == 0
                && operations.stream().noneMatch(ToolRegistry.Tool::write);
        if (!routing.directives().isEmpty() && (!readOnly || !routing.semanticSelectable()))
            throw new IllegalArgumentException("Local grammar requires a read-only, automatically selectable workflow: " + id);
        AgentResult.Action shortcut = routing.shortcut().map(value -> {
            I input = AgentAction.validate(module.inputCodec(), value.input());
            if (!readOnly) throw new IllegalArgumentException("Clarification shortcuts must be read-only");
            return new AgentResult.Action(value.labelKey(), input);
        }).orElse(null);
        RoutingProfile.Bound profile = routing.semantic().map(value -> value.bind(id, module.inputCodec(), readOnly && routing.semanticSelectable())).orElse(null);
        List<DirectiveRouting.Bound> directives = routing.directives().stream().map(value -> value.bind(id, module.inputCodec())).toList();
        // Every declaration is validated before any registry is changed; shared tools keep instance identity.
        this.tools.registerScoped(scope, operations);
        this.modules.put(id, new Entry<>(module, routing, readOnly, shortcut));
        this.variants.register(scope, Map.of(id, module));
        this.commands.register(id, routing.commands());
        if (profile != null) this.profiles.put(id, profile);
        this.directives.addAll(directives);
    }

    public synchronized void reject(Identifier id, RoutingProfile<?> profile) {
        this.checkMutable();
        if (profile.direct() || this.modules.containsKey(id) || this.profiles.containsKey(id))
            throw new IllegalArgumentException("Rejection examples require a unique non-callable ID");
        this.profiles.put(id, new RoutingProfile.Bound(id, profile.examples(), false, text -> null, ""));
    }

    public synchronized void root(AgentAction input) {
        this.checkMutable();
        this.call(input);
        if (!this.readOnly(input.id())) throw new IllegalArgumentException("Root command must be read-only");
        this.commands.root(input);
    }

    public synchronized void freeze() {
        this.checkMutable();
        this.frozen = true;
        this.variants.freeze();
        this.tools.freeze();
    }

    private void checkMutable() {
        if (this.frozen) throw new IllegalStateException("Agent registration has finished");
    }

    public AgentModule<?, C, R> get(Identifier id) {
        Entry<?, C, R> entry = this.modules.get(id);
        return entry == null ? null : entry.module();
    }

    public AgentModule<?, C, R> get(Identifier id, Predicate<Identifier> available) {
        Map.Entry<ModuleScope, AgentModule<?, C, R>> variant = this.variant(id, available);
        return variant == null ? null : variant.getValue();
    }

    private Map.Entry<ModuleScope, AgentModule<?, C, R>> variant(Identifier id, Predicate<Identifier> available) {
        return this.variants.first(id, available);
    }

    public boolean readOnly(Identifier id) {
        Entry<?, C, R> entry = this.modules.get(id);
        return entry != null && entry.readOnly();
    }

    public boolean modelSelectable(Identifier id) {
        Entry<?, C, R> entry = this.modules.get(id);
        return entry != null && entry.module().descriptor().interactive() && entry.routing().modelSelectable();
    }

    public boolean semanticSelectable(Identifier id) {
        Entry<?, C, R> entry = this.modules.get(id);
        return entry != null && entry.readOnly() && entry.routing().semanticSelectable();
    }

    public CommandRegistry commands() {
        return this.commands;
    }

    public AgentAction explicit(String text, Predicate<Identifier> available) {
        for (Entry<?, C, R> entry : this.modules.values()) {
            if (!available.test(entry.module().descriptor().id())) continue;
            AgentAction input = explicit(entry, text);
            if (input != null) return input;
        }
        return null;
    }

    private static <I extends AgentAction, C, R> I explicit(Entry<I, C, R> entry, String text) {
        I input = entry.routing().explicit().map(parser -> parser.apply(text)).orElse(null);
        return input == null ? null : AgentAction.validate(entry.module().inputCodec(), input);
    }

    public Collection<AgentModule.Descriptor> descriptors() {
        return this.modules.values().stream().map(entry -> entry.module().descriptor()).toList();
    }

    public Collection<RoutingProfile.Bound> profiles() {
        return List.copyOf(this.profiles.values());
    }

    public List<DirectiveRouting.Bound> directives() {
        return List.copyOf(this.directives);
    }

    public List<AgentResult.Action> shortcuts() {
        return this.shortcuts(_ -> true);
    }

    public List<AgentResult.Action> shortcuts(Predicate<Identifier> available) {
        return this.modules.entrySet().stream().filter(entry -> available.test(entry.getKey()))
                .map(entry -> entry.getValue().shortcut()).filter(Objects::nonNull).toList();
    }

    /**
     * Low-confidence matches may suggest registered read-only actions, but never execute them automatically.
     */
    public List<AgentResult.Action> suggestions(String text, List<ModelRoute.Candidate> candidates, Predicate<Identifier> available) {
        List<AgentResult.Action> choices = new ArrayList<>();
        for (ModelRoute.Candidate candidate : candidates) {
            if (candidate.similarity() <= 0) continue;
            Identifier id = Identifier.tryParse(candidate.moduleId());
            Entry<?, C, R> entry = this.modules.get(id);
            if (entry == null || !entry.readOnly() || !available.test(id)) continue;
            RoutingProfile.Bound profile = this.profiles.get(id);
            AgentAction parsed = profile == null || !profile.direct() ? null : profile.arguments().parse(text);
            String label = profile == null ? "" : profile.choiceLabelKey();
            if (label.isBlank() && entry.shortcut() != null) label = entry.shortcut().labelKey();
            if (parsed != null && !label.isBlank()) choices.add(new AgentResult.Action(label, parsed));
            else if (entry.shortcut() != null) choices.add(entry.shortcut());
        }
        return choices.isEmpty() ? this.shortcuts(available) : List.copyOf(choices);
    }

    public Map<String, ModelRoute.Capability> capabilities() {
        return this.capabilities(_ -> true);
    }

    public Map<String, ModelRoute.Capability> capabilities(Predicate<Identifier> available) {
        Map<String, ModelRoute.Capability> capabilities = new LinkedHashMap<>();
        this.modules.forEach((id, entry) -> {
            if (this.modelSelectable(id) && available.test(id)) {
                AgentModule.Descriptor descriptor = entry.module().descriptor();
                capabilities.put(id.toString(), new ModelRoute.Capability(descriptor.description(), descriptor.schema(),
                        entry.routing().selection() == ModuleRouting.Selection.EXPLICIT_ONLY));
            }
        });
        return Collections.unmodifiableMap(capabilities);
    }

    public Codec<ModelRoute> modelCodec() {
        return this.modelCodec(_ -> true);
    }

    public Codec<ModelRoute> modelCodec(Predicate<Identifier> available) {
        List<MapCodec<? extends AgentAction>> capabilities = new ArrayList<>();
        for (Entry<?, C, R> entry : this.modules.values())
            if (this.modelSelectable(entry.module().descriptor().id()) && available.test(entry.module().descriptor().id()))
                capabilities.add(entry.module().inputCodec());
        return ModelRoute.codec(capabilities);
    }

    public <I extends AgentAction> Call<I, C, R> call(I input) {
        return this.call(input, _ -> true);
    }

    public <I extends AgentAction> Call<I, C, R> call(I input, Predicate<Identifier> available) {
        Map.Entry<ModuleScope, AgentModule<?, C, R>> variant = this.variant(input.id(), available);
        if (variant == null) throw new AssistantException(Reason.CAPABILITY_UNAVAILABLE);
        AgentModule<?, C, R> module = variant.getValue();
        if (module.inputCodec() != input.codec()) throw new AssistantException(Reason.INVALID_INPUT);
        // Registration ties this exact codec to I; keep the erased cast at this one boundary.
        @SuppressWarnings("unchecked") AgentModule<I, C, R> typed = (AgentModule<I, C, R>) module;
        return new Call<>(variant.getKey(), typed, input);
    }

    public AgentAction button(Identifier id, Map<String, String> arguments) {
        Entry<?, C, R> entry = this.modules.get(id);
        if (entry == null || !entry.module().descriptor().interactive())
            throw new AssistantException(Reason.CAPABILITY_UNAVAILABLE);
        return this.button(entry, new ActionArguments(arguments));
    }

    private <I extends AgentAction> I button(Entry<I, C, R> entry, ActionArguments arguments) {
        try {
            I input = entry.routing().buttonDecoder().apply(arguments);
            return AgentAction.validate(entry.module().inputCodec(), input);
        } catch (IllegalArgumentException | IllegalStateException error) {
            throw new AssistantException(Reason.INVALID_INPUT, error);
        }
    }

    private record Entry<I extends AgentAction, C, R>(AgentModule<I, C, R> module, ModuleRouting<I> routing,
                                                      boolean readOnly,
                                                      AgentResult.Action shortcut) {
    }

    public record Call<I extends AgentAction, C, R>(ModuleScope scope, AgentModule<I, C, R> module, I input) {
        public AgentResult<R> execute(C context) throws Exception {
            return this.module.execute(context, this.input);
        }
    }
}
