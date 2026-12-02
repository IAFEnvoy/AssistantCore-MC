# Assistant Core

Assistant Core is a standalone NeoForge dependency mod for Minecraft 26.1.2. It provides Agent networking, local and
model-assisted routing, workflow and tool execution, web search, AI access controls, and speech providers.

| Capability                    | API                                                                                                                       |
|-------------------------------|---------------------------------------------------------------------------------------------------------------------------|
| Routing and commands          | `HybridRouter`, `SemanticRouter`, `IntentRouter`, `CommandRegistry`                                                       |
| Local grammar and vocabulary  | `DirectiveRouting`, `DirectiveContract`, `DirectiveGrammar`, `RoutingGrammar`, `RoutingLexicon`                            |
| Model requests and accounting | `ModelClient`, `OpenAiCompatibleClient`, `ModelSettings`, `ModelGateway`                                                  |
| Network transport             | `AssistantChannel`, `ConnectionSessions`, `AgentRequest`, `AgentResponse`, `ResultResponses`                              |
| Execution and persistence     | `InteractiveRequests`, `WorkflowExecutor`, `EventExecutor`, `ToolExecutor`, `ModelExecutor`, `AgentStore`, `AgentJournal` |
| ReAct                         | `ReActLoop`, `ReActContext`, `ReActTool`                                                                                  |
| Web search and research       | `SearchProvider`, `SearchSettings`, `DeepSeekSearchClient`, `SelectingSearchProvider`, `SearchGateway`, `SearchResearch` |
| AI access                     | `ConversationMode`, `AiAccess`, `AiAccessData`, `AiStatus`, `ModelQuota`, `AiManagementCommands`                          |
| Registration                  | `AssistantResourceKeys`, `AgentAction`, `Credential`, `CredentialManager`, `ScopedRegistry`                               |
| Text to speech                | `TtsProvider`, `DeepSeekTtsProvider`, `AliyunTtsProvider`, `SpeechAudio`                                                  |
| Speech to text                | `AsrProvider`, `DeepSeekAsrProvider`, `AliyunAsrProvider`, `PcmWav`                                                       |
| Client microphone             | `RecognitionRecording`, `RecognitionCapture`, optional Simple Voice Chat integration                                      |

The host supplies credentials, configuration and the available actions. It owns game logic, microphone session lifetime,
audio playback, and usage storage. Protocol serialization uses Gson and Mojang DataFixerUpper, which Minecraft supplies.

## Register actions, credentials and messages

Assistant Core creates `assistant_core:action_type`, `assistant_core:credential_type`,
`assistant_core:agent_request_type` and `assistant_core:agent_response_type` during NeoForge registry creation. Use
`DeferredRegister.create(AssistantResourceKeys.ACTION_TYPE, MOD_ID)` or `AssistantResourceKeys.CREDENTIAL_TYPE` on your
mod bus to contribute typed codecs. Actions serialize their entry ID as `moduleId`, and credentials serialize theirs as
`type`. Each mod supplies its own entry namespace.

Use `ModuleRegistry` and `ToolRegistry` for per-instance workflow and tool registrations. It resolves an enabled local
or exported implementation and can be frozen once assembly is complete. Use a `CredentialManager` for each service to
map credential implementations to provider factories.

`AssistantServices.SEARCH`, `AssistantServices.TTS` and `AssistantServices.ASR` are shared provider factories. Assistant
Core registers DeepSeek for all three capabilities, DashScope for TTS, and Aliyun NLS for ASR. Supply a matching `SpeechCredentials` value with the
host's credentials, or register another credential class and its factory on the relevant manager. Each call to `create`
returns a new provider that the caller closes after use.

## Extend text annotations

Register a `TextAnnotationProcessor` in `assistant_core:annotation_processor` to annotate input for your mod's scope.
For a custom payload, implement `TextAnnotations.Annotation` and register its `StreamCodec` in the synchronized
`assistant_core:annotation_type` registry on both sides. Return that same codec from `streamCodec()` and use `withSpan()`
to support slicing. Consumers can retrieve the payload with `TextAnnotations.ofType`. Offsets refer to the original text
in UTF-16 units. The host validates annotation data against its current game state before using it.

Reference and quantity annotations are built in. A reference candidate can identify a registry entry or a tag.
`RegistryTextNames.collectTags` indexes localized tag names from the supplied registry.

## Connect a host mod

Create an `AssistantChannel` with the host namespace and a codec for its optional request attachment. Register the
channel with the host's NeoForge payload registrar and bind the client handler on the physical client. Register extra
message codecs in the shared request and response registries. `AgentResult.codec` takes the host's card codec, and
`ResultResponses` supplies reply and notice codecs for that result type. `ConnectionSessions` associates asynchronous
replies with the original player connection.

Supply enabled workflow scopes, storage transactions and prompts to the execution components. The host owns gameplay
authority, conversation history presentation and the choice of persistent storage. ReAct takes a `MapCodec` and JSON
Schema for each tool and answer.

Attach `AiManagementCommands` to the host's Brigadier root. Its host adapter supplies world policy storage, player
permissions and the callback that refreshes online sessions. The four modes are `offline`, `standard`, `extended` and
`free`. The host supplies its default daily limit and SavedData ID. System uses `/system ai` and keeps
`system:ai_access` as its SavedData ID.

## Local routing grammar

Modules can add `.directive(DirectiveRouting.literal(action, chineseWords, englishWords))` or
`.directive(DirectiveRouting.query(inputCodec, argumentParser, chineseWords, englishWords))` to `ModuleRouting`.
The query helper requires a `query` field and binds it through `$query`. For multiple views or structured fields,
construct a `DirectiveRouting` with its own operation ID and `DirectiveContract`. Core validates all resulting actions
against the module's registered codec. Grammar declarations are accepted only for interactive read-only workflows with
normal automatic selection; confirmation and write workflows retain their existing explicit entry points.

Use `new SemanticRouter(settingsSupplier)` and supply immutable vocabulary and grammar snapshots through
`HybridRouter.reload(vocabulary, grammars)`, before `start` and after each successful host resource reload. Hosts can
obtain their scoped resources with `RoutingLexicon.forScope(server, scope)` and `RoutingGrammar.forScope(server, scope)`.
The original stream-based `SemanticRouter` constructor and seven-argument `ModuleRouting` constructor remain available.

Datapack files live under `data/<namespace>/assistant_core/routing_grammar/*.json` and `routing_lexicon/*.json`.
Both use `scope` and `language`. Grammar files contain `phrases` with `pattern`, optional `set`, and nondecreasing `phase`;
patterns compose literal phrases and `<field@resolverType>` slots. Vocabulary files contain `concepts` (aliases by concept)
and `weights` (concept weights from 0.1 to 5.0). Module-declared operation words are added to the host grammar per language.
Override `SemanticRouter.Context.resolveRoutingField` to resolve custom slots without network I/O. Built-ins are `text`,
`identifier` and `integer`; resolved values are selectors, never authority or permission grants.

Complete grammar matches precede the exact intent cache and lexical ranking. Equally specific conflicting parses or
parser limits fall back instead of selecting by similarity. The host-contract overload of `DirectiveGrammar.parse`
prefers the most literal accepted parse; the original two-argument parser retains its ambiguity behavior. All paths
retain language, complexity, read-only, availability and cancellation checks. `SHADOW` records results without routing;
`OFF` skips grammar and lexical matching. Reload atomically replaces grammar and lexical indexes, and versions cache
keys so an earlier snapshot cannot populate the current cache. Diagnostics use `directive-lexical-tfidf-v2` and
`GRAMMAR_MATCH` / `GRAMMAR_AMBIGUOUS` / `GRAMMAR_LIMIT` reasons. A grammar match's numeric diagnostic fields are 1 to
denote a complete parse, rather than measured similarity or confidence.

## Web search and billing metadata

`com.iafenvoy.assistant.search` contains the Search / Fetch contracts and codecs, validated `SearchSettings`, the
DeepSeek HTTP client, request-scoped provider selection, usage accounting and research synthesis. Run network calls on
a worker thread. `SelectingSearchProvider` takes a host factory which snapshots the selected account and connection
settings for each request; closing it cancels active providers. Supply custom settings with
`new DeepSeekSearchClient(settings, apiKey)`, or register another `SearchProvider` factory on `AssistantServices.SEARCH`.

`SearchGateway.onUsage` accepts a listener whose `begin(player, operation)` is called before I/O and returns a completion
observer. The observer receives immutable `Usage` with the operation, success, billable-result flag, unknown-result flag
and completion time, including cancellation and failure. Each record represents one attempted request. Successful empty
searches or blank pages are not billable; timeouts, transport errors and invalid responses have unknown billing outcome.
Core never reads pricing configuration, calculates money or writes usage storage. The host may capture its price in
`begin`, calculate the estimate on completion and persist it on its own thread.

`SearchResearch.answer` shares the host's `ReActContext.Execution` budget. The host supplies prompts, authorized
Search / Fetch callbacks, a permission guard and recovery policy. Core bounds excerpts, deduplicates sources, restricts
fetches to exact observed URLs, validates citations and preserves acquired evidence if synthesis cannot finish. It does
not automatically grant search access or retry paid operations. `SearchResearch.nativeAnswer` handles a model reply
through the same result contract without an independent Search / Fetch call.

DeepSeek native search request formatting, protocol detection and source/citation decoding live in `model`. Use
`ModelClient.Options.WEB_SEARCH` only when the host authorizes it and `supportsWebSearch()` is true. Native model
search has normal token usage through `ModelGateway`; it does not generate separate Search / Fetch usage records.

## Client microphone

Create a `RecognitionRecording` per user-started ASR session. Call `open()` on a background worker, then pass the
recording
to the provider as its audio source. `finish()` ends capture and leaves the buffered frames available for recognition.
`close()` cancels capture and clears the buffer.

With Simple Voice Chat installed, Assistant Core uses its selected input device for independent 16 kHz PCM capture
and suppresses voice chat transmission during capture. Java Sound supplies the default input when Simple Voice Chat
is absent. The integration is built against Simple Voice Chat 2.6.26+26.1.2, a compile-only and local development
dependency.

## Build and install

Use Java 25 and run `./gradlew build` or `gradlew.bat build`. The build produces
`build/libs/assistant-core-<version>.jar`.
ModDev provides client, server, game-test and data generation runs. `publish` writes to the local `repo/` directory.
Install it alongside System or Psychic on the client and server.

## Develop with System or Psychic

Place the `AssistantCore` checkout alongside the consumer's checkout. Their Gradle settings link it as
`:assistant-core`. For a different checkout location, pass `-Passistant_core_dir=/path/to/AssistantCore`. Each Gradle
root writes its own build outputs.

The consumer GitHub workflows check out `<owner>/AssistantCore` on `main` alongside their own source. The repository and
ref can be set through the `ASSISTANT_CORE_REPOSITORY` and `ASSISTANT_CORE_REF` repository variables.
