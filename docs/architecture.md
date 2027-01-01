# Architecture

This document is a developer-facing overview of Knotwork, an on-device AI
agent for Android. It is intended for contributors and external readers who want to
understand the shape of the codebase without reading every file. For
end-user guidance, see [`docs/user-guide.md`](user-guide.md); for recipes
on adding new functionality, see [`docs/extending.md`](extending.md).

All diagrams below are written in [Mermaid](https://mermaid.js.org/) and
render natively in GitHub markdown — no external tooling required.

---

## 1. Clean Architecture overview

The codebase is split into three Gradle modules:

```
:app        — Android application; hosts presentation / domain / data layers
:catalog    — Knotwork design-system Android library (theme, tokens, components)
:tools-probe — Debug-only companion app for the AppFunctions end-to-end test
```

Inside `:app`, the source tree is split into the three Clean Architecture
layers under `app/src/main/java/app/knotwork/android/`:

```
app/
├── presentation/   # Jetpack Compose UI, ViewModels (MVVM)
├── domain/         # Use cases, agent logic, tool abstractions, models
└── data/           # Repository implementations, engines, I/O, services
```

Dependencies flow strictly inward — `data` and `presentation` both depend
on `domain`, but `domain` depends on nothing else in the project. The
`domain` layer contains zero Android-framework imports (`android.*`,
`androidx.*`) and is pure Kotlin plus Coroutines.

`:catalog` is a leaf module: it exports `KnotworkTheme` and design-system
primitives, and depends on Compose only. `:app` consumes it as an
`implementation` dependency from the presentation layer; no domain or
data code is allowed to reference `:catalog`.

```mermaid
flowchart LR
    subgraph App[":app"]
        Presentation[presentation/<br/>Compose · ViewModels]
        Domain[domain/<br/>UseCases · Engine · Models · Repositories - interfaces]
        Data[data/<br/>Repositories - impl · LiteRT · Room · MCP · Services]
    end
    Catalog[":catalog<br/>Knotwork theme · tokens · components"]

    Presentation -->|depends on| Domain
    Data -->|implements| Domain
    Presentation -->|consumes| Catalog
```

Each layer maps onto concrete packages:

| Layer          | Packages                                                                                          |
|----------------|---------------------------------------------------------------------------------------------------|
| `presentation` | `presentation/ui/{about,automation,chat,common,components,discover,files,help,memory,models,monitoring,more,navigation,onboarding,orchestrator,pipeline,prompts,settings,skills,splash,taskmonitor,tools,triggers}`, `presentation/{common,notifications,receivers,run,share,shortcuts,state,theme,tile}` |
| `domain`       | `domain/{constants,engine,memoryio,models,pipelineio,presetl10n,prompt,promptio,promptpack,report,repositories,services,settings,skillio,text,triggerio,usecases}` |
| `data`         | `data/{audio,engine,local,logging,mappers,mcp,network,prompt,repositories,services,testing,tools}` |

Cross-layer wiring is handled by **Hilt**. Modules in `di/` provide
external dependencies (Room, Retrofit, LiteRT, prompt-variable providers,
local-tool executors) and bind data-layer implementations to domain-layer
interfaces.

### 1.1. App shell and navigation

The presentation layer is hosted by a single `NavHost` declared in
`presentation/ui/navigation/AppNavGraph.kt`. The graph wires:

- **Splash** → **Onboarding** (only when `AppStateSettings.isFirstLaunch`
  is `true`) → **Chat tab**. After onboarding, the flag is persisted as
  `false` so subsequent launches go straight to Chat.
- Four top-level **tabs** rendered by `AppShellScaffold`'s Material3
  `NavigationBar` — **Chat / Pipelines / Tools / More** — chosen over a
  drawer so the primary destinations stay one tap away.
  Tab state — back-stack, scroll position, ViewModel state — is preserved
  across switches and rotations using the canonical
  `popUpTo(startDestination) { saveState = true } + restoreState = true`
  pattern.
- **Secondary destinations** live as additional `composable(...)` entries
  reachable from inside a tab. The pipelines tab is a nested `navigation { }`
  graph so the library and editor share a single `OrchestratorViewModel`
  scoped to the graph entry. The More tab is the umbrella for the thirteen
  secondary surfaces, grouped into four named sections (Automation, Your
  content, Building blocks, App); the sections are labels rendered by
  `MoreContent`, not destinations.
- **Which tab is highlighted, and whether Back exits, are derived from the
  back stack** (`presentation/ui/navigation/TabOwnership.kt`), not from a
  `route → tab` table. A screen belongs to the tab it was opened from, so a
  destination added to the graph cannot silently highlight nothing. A tab root
  is entered only through `navigateToTab`, never pushed on top of another
  subtree's stack; a surface that must be reachable from two subtrees is
  registered at two routes instead (`NavRoutes.SETTINGS_TOOLS_MANAGE`).
- **Modal sheets** (`NodeConfigSheet`, `ConsolePane`, `AddMcpServerScreen`)
  share a single `KnotworkModalRoute` wrapper that combines Material3
  `ModalBottomSheet` with `PredictiveBackHandler` so Android 14+
  predictive-back animates the sheet in lockstep with the user's drag.
- Deep-links: `knotwork://chat/{threadId}` resolves to the parameterised
  `chat/{threadId}` route, forwarding the thread id to `ChatHomeViewModel.switchSession`.

Bottom-nav visibility per route is decided by the pure
`shouldShowBottomNav(route)` function (`BottomNavVisibility.kt`) — the
bar is hidden on Splash, Onboarding, Pipeline editor (full-screen
canvas), and any `sheet/...` route. While the user is on a tab's
start-destination, `BackHandler` short-circuits the system Back gesture
to `activity.finish()` so Back exits the app rather than switching tabs.

### 1.2. Presentation: ViewModel coordinator and domain delegates

A screen ViewModel consolidates everything its screen renders into a single
immutable state class exposed through one `StateFlow` (e.g.
`ChatHomeViewModel` → `ChatHomeScreenState`), and every mutation funnels
through `_state.update { it.copy(...) }`. To stop such a ViewModel growing into
a God-object, each cohesive responsibility is extracted into a **delegate**
class and the ViewModel becomes a thin coordinator:

- A delegate shares two things with the ViewModel: the `viewModelScope` (passed
  into its constructor, so its coroutines live and die with the ViewModel) and
  the single `MutableStateFlow` of screen state — the **common reducer**, which
  the delegate mutates through the same `update { it.copy(slice = ...) }`. So the
  screen still collects one `StateFlow<ChatHomeScreenState>` and observable
  behaviour is unchanged.
- Delegates are **exposed** on the ViewModel (`val console`, `val voice`, …) and
  the screen calls `viewModel.<delegate>.method()`; one-shot events live on the
  delegate that owns them (`viewModel.<delegate>.<events>`). The ViewModel keeps
  only the cross-cutting **core**: in chat-home that is the send cycle, the live
  run collector (`attachToLiveRun` + `handleOrchestratorState`), the
  thread-switch hub (`selectThread`), session init / message stream / token
  meter, and the resting-state machine.
- Where a responsibility genuinely spans two delegates (e.g. the pipeline
  subtitle depends on both the session cache and the default-pipeline binding),
  the delegates are wired with **lambda seams** rather than hard references, so a
  single atomic state emission is preserved without a construction cycle. The
  same pattern lets a delegate drive a core operation it does not own — the HITL
  and reattach delegates re-attach the live collector through an `attachToLiveRun`
  seam, and the reattach delegate restores suspension cards through seams into
  the HITL delegate.

`ChatHomeViewModel` is decomposed into nine delegates — `ChatHomeConsoleDelegate`
(console pane), `ChatHomeRunDelegate` (the run strip: settings, check, run
again, trace export), `ChatHomeVoiceDelegate` (voice input), `ChatHomeAttachmentDelegate`
(image attachments), `ChatHomeTransferDelegate` (import / export / save-to-memory),
`ChatHomePipelineBindingDelegate` (pipeline subtitle + fallback),
`ChatHomeThreadsDelegate` (sessions + drawer + CRUD), `ChatHomeHitlDelegate`
(approval / clarification), and `ChatHomeReattachDelegate` (reattach /
interrupted-run) — each owning a slice of `ChatHomeScreenState`. Shared pure
transformers (`restingVisual`, `withPendingCleared`, `isRestingOrCold`,
`withConsoleProjectionsCleared`) live as `internal` top-level functions in
`ChatHomeStateReducers.kt` / the console delegate file. The coordinator itself is
left around the agent-execution core that the delegates orchestrate around.

`OrchestratorViewModel` — the one view model the pipeline library and editor
share — follows the same pattern with four delegates:
`OrchestratorLibraryDelegate` (the saved list, the default pipeline and
entry-surface bindings, open / create / rename / duplicate / delete),
`OrchestratorTransferDelegate` (importing a file or bundle, exporting a
bundle), `OrchestratorPresetsDelegate` (pipeline and prompt presets) and
`OrchestratorNodeSheetDelegate` (what the node settings sheet lists, and the
prompt preview). It keeps the open pipeline: editing its graph, saving it, and
the validation wording, which lives in the pure `OrchestratorErrorText` so a
save, an import and a preset save word the same failure alike. Each delegate
takes its collaborators as one injected holder (`Orchestrator…UseCases` /
`…Sources`), so the view model's constructor names five things rather than
twenty-three.

### 1.3. Interface language

The screens come in English, Russian and Spanish (`localeFilters` in
`app/build.gradle.kts`). The choice is Android's per-app language:
`AppLanguageRepository` in `domain`, on `LocaleManager` in `data`, so
*Settings → About → Language* and the phone's own per-app language page
read and write one value. The App Bundle ships every language to every
install (`bundle.language.enableSplit = false`): Play would otherwise
install only the phone's language.

Android re-creates the screens in the new language and the process lives
on, which sets where words may live:

- `domain` and `data` hold no displayed wording of their own. A failure the
  app words itself travels as a type (`ModelLoadError`, `ConnectionFailure`)
  and the screen names it. A name the app gives and a row it saves in a chat
  come through a `domain` port (`DefaultNames`, `ChatSystemRows`) and are
  stored as written, in the language of the moment.
- A ViewModel outlives the re-creation, so it hands its screen a resource
  id or a typed value, and the screen resolves it.
- What a model reads — system prompts, tool descriptions, tool results —
  stays in English.

Two kinds of text live outside string resources. A bundled preset keeps
its English JSON; `domain/presetl10n` lays over it the translation from
`assets/presets/l10n/<lang>.json`, and applies each text only to the
English it was written for. The FAQ and the troubleshooting guide have a
translated copy in `assets/docs/<lang>/`, each with its own heading index.

The rules are in [code-style.md](code-style.md#interface-text).

---

## 2. Data flow — life of a user message

The most common code path in the app is: the user types a message in the
chat screen and receives an agent response. The diagram below shows the
key actors and the order in which they collaborate.

```mermaid
sequenceDiagram
    autonumber
    actor User
    participant UI as ChatHomeScreen<br/>(Compose)
    participant VM as ChatHomeViewModel
    participant UC as AgentOrchestratorUseCase
    participant Queue as TaskQueueManager<br/>(serial worker)
    participant Engine as GraphExecutionEngine
    participant Ctx as NodeContextBuilder
    participant Exec as NodeExecutor
    participant LLM as LiteRtRepository /<br/>CloudLlmProvider
    participant Repo as ChatRepository<br/>(Room + SQLCipher)

    User->>UI: types message
    UI->>VM: sendMessage(text)
    VM-->>UI: pending user row (SendingUserTurn)
    VM->>UC: invoke(text, sessionId)
    UC->>Queue: enqueueTask(task)
    Queue-->>VM: AgentOrchestratorState.Queued (another run is active)
    Queue->>Repo: save user ChatMessage (persistUserMessage)
    Queue->>Engine: execute(pipelineGraph, executionContext)
    loop For each node in topological order
        Engine->>Ctx: build(input, NodeContextConfig)
        Ctx-->>Engine: assembled prompt
        Engine->>Exec: execute(node, assembledInput)
        Exec->>LLM: generate(prompt) / call tool
        LLM-->>Exec: Flow<String> tokens / ToolResult
        Exec-->>Engine: NodeOutput.State (console events)
        Engine-->>VM: AgentOrchestratorState via the session's flow (consoleLines)
    end
    Exec->>Repo: OUTPUT node saves agent ChatMessage (isFinal = true)
    Exec-->>Engine: NodeOutput.Result (final text)
    Repo-->>VM: Flow<List<ChatMessage>> emission
    VM-->>UI: ChatHomeUiState (StateFlow)
    UI-->>User: rendered reply
```

Step-by-step notes:

1. The Compose layer is **stateless with respect to data** — `ChatHomeScreen`
   only observes `ChatHomeUiState` (a `StateFlow`) and forwards user input
   to `ChatHomeViewModel`. There are no direct repository or use-case calls
   from any `@Composable`.
2. `ChatHomeViewModel.sendMessage(...)` shows the message at once as a
   pending row (`SendingUserTurn`, matched to the stored row by its send
   time) and hands the prompt to `AgentOrchestratorUseCase`, which enqueues
   it on `TaskQueueManager`. The queue runs one pipeline at a time: while
   another run (a trigger, a share, another chat) holds the worker, the
   session's state is `AgentOrchestratorState.Queued`, which the chat shows as
   waiting rather than generating.
3. When the worker picks the task up, it writes the user message into the
   chat (`persistUserMessage` — also on the cancellation path, so a message
   stopped while still queued is not lost), resolves the pipeline bound to
   the session (or the default one if the binding is `null`) and asks
   `GraphExecutionEngine` to run the graph.
4. `GraphExecutionEngine` walks the graph in topological order. For
   every node, it consults `NodeContextBuilder` to assemble the input
   prompt out of the blocks selected by the node's `NodeContextConfig`
   (see §3.2).
5. The matching `NodeExecutor` (one per `NodeType`, registered via Hilt
   multibinding) runs the node. Long-running nodes (`LITE_RT`, `CLOUD`)
   emit token-streaming and progress events as `NodeOutput.State`
   values; the terminal `NodeOutput.Result` carries the node's textual
   output to the engine. A node that fails reports it in that result; the
   engine ends the run with a single `AgentOrchestratorState.Error`, or —
   inside a queue whose `stopOnError` is off — makes the error that item's
   result and goes on.
6. While the graph executes, the engine emits
   `AgentOrchestratorState.ConsoleLog` events. The view-model folds
   them into the `consoleLines` flow exposed by `ChatHomeViewModel`,
   which `ChatHomeScreen` renders inside the dedicated console
   `ModalBottomSheet` overlay (opened from the agent-status pill above
   the composer). The console pane is **independent of the chat state
   machine** — it stays mounted across `Generating → HitlConfirm →
   Clarification` transitions instead of being a sealed `ChatHomeUiState`
   variant.
7. Intermediate node outputs are persisted with `isFinal = false`. The
   main message list filters those out via
   `ChatRepository.getDisplayMessagesForSession(...)`, but they remain
   available for debugging and export paths.
8. The final agent reply (`isFinal = true`) is saved through the
   repository by the `OUTPUT` node's executor; the resulting `Flow`
   emission updates the `messages` flow exposed by `ChatHomeViewModel`
   and the UI re-composes.
9. On the terminal `Completed` state, `ChatHomeViewModel` notifies the
   app-scoped `MemoryAutoExtractionCoordinator` (domain service). After a
   30-second per-session debounce — and only when
   `MemorySettings.autoExtractEnabled` is set — it runs
   `MemoryExtractionUseCase`. `MemoryModelCheck` first makes sure the active
   model is up to it: once per model file it asks the model about a few control
   messages, ordinary questions and plain facts. Every answer is stored as it
   comes, so a check cut short by the next reply goes on where it stopped. A model
   that mistakes one for the other gets no extraction (Settings → Memory names it).
   `PersonalStatementCheck` then asks the local
   model one question about each of the user's messages that no pass has read
   yet (`MemoryExtractionProgress` remembers them while the process lives):
   does it say anything about the user. If none does, the pass ends there,
   because a model told to extract facts where there are none makes some up.
   A pass that is cancelled or fails leaves its messages unread for the next
   one. Otherwise a second local-model pass distils
   durable facts from the recent dialogue — the user's and the assistant's
   turns only; tool observations and other `SYSTEM` rows are never read —
   embeds them with the active
   `EmbeddingProvider`, and finds each fact's nearest stored chunk. Below the
   provider's candidate threshold (`EmbeddingSimilarityScale.supersedeCandidate`)
   the fact is new. At or above it the vector has only found a candidate, so
   `MemorySupersedeJudge` asks the local model whether the fact restates the
   chunk (skipped), updates it (the chunk is replaced in place and its old text
   goes to `memory_chunk_history`; a pinned chunk is never replaced — the update
   is stored beside it and linked in `memory_pending_updates`), or is a different
   fact (saved as new, as is any fact the judge cannot decide on). New facts go
   to `memory_chunks` tagged with `MemorySource.ChatSession`. This is
   fire-and-forget background work and never blocks or fails the chat.

### 2.1. Memory export / import and lazy re-embedding

Long-term memory is portable between devices. The `domain/memoryio`
gateway (`MemoryJsonSerializer`) serialises `memory_chunks` to a
`schemaVersion: 1` JSON document — stamped with the active
`embeddingProviderId` and an `exportedAt` timestamp — driven from
**Settings → Memory → Export** through a SAF stream
(`ExportMemoryBaseUseCase`). The provenance field reuses
`MemorySourceJson`, the same codec the Room `source` column converter
uses, so the on-disk encoding and the column stay identical.

Import (`MemoryImportUseCase`) parses the file (`Success` /
`SchemaMismatch` / `Failure`) and reconciles it under a user-chosen
strategy: **Merge** (insert only ids not already present) or **Replace**
(an atomic wipe-and-load, a no-op when the document carries no chunks),
preserving each chunk's id, provenance and tags. The parser
rejects chunks with a malformed embedding (empty array / non-finite
value) so a corrupt vector never reaches the store. Two fields that decide
whether a chunk is retrieved at all are not taken from a file: every chunk is
imported unpinned (the count of pins the file carried,
`MemoryExportDocument.pinnedInFile`, becomes a notice in the import dialog),
and a `timestamp` later than the parse is capped to it.

Each chunk carries its earlier versions (`memory_chunk_history`) under an
optional `history` key — additive, so `schemaVersion` stays 1. On import a
version is only ever history: it is stored with its chunk in the same
transaction (`MemoryHistoryDao.importChunks`), never as a chunk of its own; at
most ten of the newest are kept and their dates are capped like a chunk's. A
chunk waiting to update a pinned one is exported as an ordinary chunk — pins
are not taken from a file, so neither is the pair.

When the document's embedding provider differs from the importing
device's active **resolved** provider — `EmbeddingProviderResolver.resolve()`,
which accounts for the on-device fallback when the selected provider is
unavailable and is the same provider retrieval embeds queries with, not
the raw persisted setting — the inserted vectors live in an incompatible
space, so each chunk is flagged `needsReembedding` and the import
schedules a background pass through the `MemoryReembedScheduler` domain
seam (`APPEND_OR_REPLACE` so a second import always chains a fresh drain
rather than being coalesced away while a pass runs). `MemoryReembedWorker`
(a WorkManager `@HiltWorker`, mirroring `MemoryCompactionWorker`) then runs
`RecomputePendingEmbeddingsUseCase` off the hot path — re-embedding the
pending chunks in bounded batches (so a multi-thousand-chunk import neither
issues one oversized request nor loses progress on a mid-corpus failure)
and clearing the flag — with WorkManager retry/backoff if the provider is
temporarily unavailable. The pass waits for a battery that is not low only when
it goes over the network. Retrieval never blocks on this; it simply
tolerates the not-yet-repaired chunks (whose cross-space vectors score ~0)
until the worker finishes. As a safety net for a one-off pass that was lost
(process killed before the enqueue persisted) or exhausted its retries,
`MemoryReembedScheduler.rearmIfPending()` re-arms the worker whenever
`countMemoriesNeedingReembedding()` is non-zero: when the app opens
(`StartupMaintenance`), when the foreground service starts and when a background
run begins. It keeps a pass that is still waiting or retrying instead of queueing
another behind it. The manual *Settings → Memory → Re-embed* action shares the
same flag-clearing write so the two repair paths converge. That write names the
text the vector was computed from: a memory the user edited while the pass ran
already has a vector of its new text and is left alone.

The change of the bundled model goes the same way. Up to 0.15.0 the on-device
provider was an English model (id `use`) with vectors of 100 numbers; today's is
multilingual (id `muse`) with 512. `rearmIfPending()` first runs
`FlagOutdatedEmbeddingsUseCase`, which flags every chunk whose vector has exactly
100 numbers — no other provider makes such vectors — so memory answers again
soon after the update without anything being asked of the user. It does so only
while the on-device model is the one in use: recomputing with OpenAI would send
the text of every memory out, and that stays the user's decision. The check
repeats after a memory import (a file exported right after the update can name
`muse` and still carry the old vectors) and when the Settings screen sees the
on-device model take over from another provider. A restore from a backup is
completed first: until the user's OpenAI key is back, the on-device model stands
in for OpenAI. A background run that is the first thing to start after the update
arms the pass but does not wait for it, so that one run can still miss memories.
A stored setting that says `use` is read as `muse`; an export that says `use`
counts as made by another provider.

### 2.2. Long-term memory lifecycle

Long-term memory is a vector store (`memory_chunks`) of durable facts
distilled from past conversations. The diagram below traces one fact from
the message that states it, through storage, to the moment a *later*
session retrieves it into a node's prompt — plus the background compaction
loop that keeps the table dense. Only the on-device LLM and the embedding
backend are model-dependent; everything else is plain domain code.

```mermaid
flowchart TB
    subgraph Extraction["Extraction (after a run completes)"]
        Done[Pipeline Completed] --> Coord[MemoryAutoExtractionCoordinator<br/>debounce 30s · gate on autoExtractEnabled<br/>defer while agent busy]
        Coord --> Fit{MemoryModelCheck<br/>can the model tell facts<br/>from questions?}
        Fit -- no / no verdict --> Skip
        Fit -- yes --> Ask{PersonalStatementCheck<br/>does any unread message say<br/>anything about the user?}
        Ask -- no / no answer --> Skip[nothing extracted]
        Ask -- yes --> Extract[MemoryExtractionUseCase<br/>LLM distils JSON facts]
        Extract --> Embed[EmbeddingProvider.embed<br/>resolved per call]
        Embed --> Near{nearest stored chunk<br/>cosine ≥ the provider's<br/>candidate threshold?}
        Near -- no --> Store[(memory_chunks<br/>Room + SQLCipher)]
        Near -- yes --> Judge{MemorySupersedeJudge<br/>local model reads both}
        Judge -- SAME --> Drop[skip]
        Judge -- DIFFERENT / undecided --> Store
        Judge -- UPDATE --> Replace[replace in place<br/>old text → memory_chunk_history]
        Judge -- UPDATE of a pinned chunk --> Wait[waits beside it<br/>memory_pending_updates]
        Replace --> Store
        Wait --> Store
        Manual[Save to memory<br/>SaveMessageToMemoryUseCase] --> ManualEmbed[EmbeddingProvider.embed] --> Store
    end

    subgraph Retrieval["Retrieval (next session, longTermMemory node)"]
        Engine[NodeInputComposer<br/>memory retrieved once per run] --> Key[MemoryRetrievalQueryResolver<br/>interactive → userPrompt<br/>background → declared query<br/>→ node input → userPrompt]
        Key --> Retrieve[RetrieveRelevantMemoryUseCase]
        Retrieve --> Search[findSimilarMemories<br/>cosine over the full table]
        Store --> Search
        Search --> Rerank[MemoryReranker<br/>threshold · recency bonus · pinned boost · manual bonus<br/>verbatim over summaries · near-duplicate collapse]
        Rerank --> Console[ConsoleEvent.MemoryAccess<br/>+ recordUsage]
        Console --> Block[NodeContextBuilder<br/>--- Long-Term Memory ---]
        Block --> LLM[Node executor → LLM]
    end

    subgraph Compaction["Compaction (background)"]
        Worker[MemoryCompactionWorker<br/>daily · or maxMemoryChunks watch] --> Compact[MemoryCompactionUseCase]
        Store --> Compact
        Compact --> Cluster[KMeansClusterer<br/>k = √N / 2]
        Cluster --> Consolidate[LLM consolidates clusters ≥ 3<br/>pinned chunks exempt]
        Consolidate --> Verify[CompactionCoverageVerifier<br/>summary vs cluster centroid]
        Verify --> Replace[replaceWithConsolidated<br/>→ MemorySource.Compaction<br/>only verified originals deleted]
        Replace --> Store
    end
```

Key invariants:

1. **One retrieval per run.** The engine memoises the result of the first
   memory-enabled node's lookup, so multiple memory-enabled nodes in a graph
   share a single embed + search rather than re-querying per node. The search
   key itself comes from `MemoryRetrievalQueryResolver` and therefore depends on
   the run's origin — an interactive run searches with the user's message, a
   background run with the pipeline's declared key, else the text arriving at
   that first node, else the prompt. Because the key is resolved inside the same
   memoisation, choosing it costs nothing extra.
2. **Same embedding space.** Both extraction and retrieval resolve the
   *active* provider via `EmbeddingProviderResolver`, so a query is always
   embedded with whatever produced the stored vectors; a mismatch (e.g. a
   chunk imported under a different provider) scores ~0 until re-embedded
   (see §2.1).
3. **Pinned is sacred.** Pinned chunks carry an extra boost, bypass the
   threshold filter on retrieval, win any near-duplicate collapse they take
   part in, and are never compaction candidates — the one mechanism a user
   has to guarantee a fact stays findable. A chunk the user saved by hand
   (`MemorySource.Manual`) carries a smaller flat bonus (0.03, below the 0.15
   recency bonus), so at about equal relevance and age the user's wording
   outranks a model's extraction; it never buys admission past the threshold.
4. **Age never hides a fact.** `findSimilarMemories` scans the *entire*
   `memory_chunks` table on every query — there is no recency window on
   visibility — and `MemoryReranker` scores age as an **additive** bonus, so
   no chunk can be pushed below the relevance threshold by getting old. The
   same full-pool rule applies to the extraction dedup check. The pool stays
   bounded by the compaction hard-limit (`maxMemoryChunks`), which is the
   explicit performance cap.
5. **A summary never silently replaces a fact.** Compaction deletes only the
   cluster members its generated summary is *verified* to cover
   (`CompactionCoverageVerifier`: at least as close to each member as the
   cluster's own centroid, within a small margin), and writes the summary plus
   those deletions in a single transaction. Members the summary failed to cover
   stay stored verbatim, and so does a member the embedder cannot tell apart
   from another member (`EmbeddingSimilarityScale.indistinguishable`: 0.80 on the
   built-in encoder, where a doctor's and a dentist's appointment on one day score
   0.82), and one the
   summary cannot be compared with, being embedded by another provider; a
   summary covering fewer than two members is discarded entirely. On the read
   side the same contract holds in reverse — a summary is dropped from the
   results whenever the source it was distilled from, or a verbatim restatement
   of it, is retrievable.
6. **One similarity metric.** Search, extraction dedup, retrieval-side
   near-duplicate collapse and compaction clustering all go through
   `MemoryVectorSimilarity`. What a score means depends on the embedder, so the
   thresholds belong to the provider (`EmbeddingProvider.similarityScale`) and
   every stage reads them from the provider it resolved — no stage can treat as
   novel what another stage treats as a duplicate.

The on-device write path is covered end-to-end by the instrumented
`MemoryLifecycleIntegrationTest` (extract → retrieve into the context block
→ survive a compaction pass over a real Room database).

---

## 3. Pipeline engine

Pipelines are first-class. A `PipelineGraph` is a directed graph of typed
`NodeModel` values connected by `ConnectionModel` edges. The engine that
runs them is `GraphExecutionEngine`, decomposed into per-type
`NodeExecutor` strategies.

The engine itself is an entry point. It validates the graph, announces an
image, builds or inherits the run tree, opens one of each per-invocation
collaborator, and hands the graph to `RunWalk`. Each step of the walk asks
the ledger first, then enters the node, replays or runs it, and handles a
failure. It then records the step, shows it to the repetition detector, and
moves on.

```mermaid
flowchart LR
    Engine["GraphExecutionEngine<br/>validate · image line · run tree"] --> Walk["RunWalk<br/>one step at a time"]
    Engine -. builds .-> Tree["RunTreeContext<br/>ledger · detector · notes · image"]
    Walk --> Ceiling{"ledger:<br/>ceiling reached?"}
    Ceiling -- "park or stop" --> Records["RunRecordWriter<br/>current node · spend · WAITING_*"]
    Ceiling -- clear --> Replay["CheckpointReplay<br/>recorded prefix"]
    Replay -- "no record" --> Live["LiveNodeStep<br/>executor · charge · soft notice"]
    Live --> Inputs["NodeInputComposer<br/>prompt · context · image"]
    Live --> Inference["RecordingNodeInference<br/>seeded, recorded model calls"]
    Live --> Records
    Walk --> Console["RunConsole<br/>console + trace, one seq"]
    Walk --> Routing["GraphRouting<br/>next node · estimate"]
    Walk --> Queue["QueueCursor<br/>items · results · summary"]
```

The collaborators, each covering one concern:

- **`RunWalk`** — the walk: the node it is on, the text it carries there and
  whether a model wrote it, the step count and estimate it reports, and the
  end of a walk that did not reach OUTPUT — a protective stop or a branch with
  nowhere left to go.

- **`RunTreeContext`** — what every invocation of one run tree shares: the
  spend ledger, the repetition detector, pending advice, the image, the
  generating model, the origin and the run header. The engine builds it for the
  root run; each node receives it in `ExecutionScope.run`, and a `PIPELINE` node
  hands it to its sub-pipeline one level deeper, extending its seed path by the
  node and visit.
- **Run header (`RunHeaders`)** — chosen once, when a root run first starts, and
  stored on its `pipeline_runs` row: the run seed, the sampler (temperature,
  top-k, top-p), the app and runtime versions and the device. A resumed run reads
  it back, so every on-device call of the run — before and after a pause — uses
  the same sampler and seeds derived from the same run seed.
- **`RunConsole`** — one invocation's console lines and trace records, in a
  single `seq` numbering that a resumed run continues. It shows console lines
  as they are pushed, and records each node's input and output — with the visit
  index and the SHA-256 of both texts — for the checkpoint replay, and each model
  call a node made. A TOOL or CLOUD node's record is flushed at once.
- **`NodeInference` (`RecordingNodeInference`)** — a node's only way to its
  model during one visit, passed in `ExecutionScope.inference`. Every on-device
  call runs on the run header's sampler with a seed derived (`RunSeeds`) from the
  run seed, the seed path, the node, the visit and the call's index, and is kept
  with its full prompt and output and what the engine ran on — model file,
  backend, context window. `LiveNodeStep` drains the kept calls into the trace
  when the node finishes, parks or fails, before the node's own record; a call is
  buffered rather than written because an executor's flow may produce on another
  coroutine than the one owning `seq`. A cloud call leaves only a note of the
  provider. No executor calls the engine around this seam
  (`LocalInferenceSeamKonsistTest`).
- **`GraphRouting`** — where the run goes after a node, from the graph's edges
  and the node's verdict: IF_CONDITION's `True`/`False` edge, INTENT_ROUTER's
  labelled edge or its fallback, EVALUATION's verdict port, otherwise the first
  edge. It also gives a routing node its choices and estimates the steps ahead
  for the progress indicator.
- **`QueueCursor`** — one QUEUE_PROCESSOR loop: it reads the item list, hands
  each item the results before it, survives a failed item when the queue's
  `stopOnError` is off, and leaves by the `Done` edge with a summary.
- **`RunRecordWriter`** — the run record's mid-run writes: the node the run is
  on, what the tree has spent, and the WAITING_* status while a gate waits for
  an answer. It parks a run on a ceiling and consumes that question when the
  run resumes. The task queue still owns the RUNNING transition and every
  terminal status. For a run that is not persisted it writes nothing, so a
  ceiling stops that run instead of pausing it.
- **`NodeInputComposer`** — what each node sees: its system prompt with
  `$VARIABLE`s rendered, its input composed from the context blocks it opted
  into, and — for one node in the whole tree — the run's image. Memory is
  retrieved by the first node that renders it, and only once; chat-history
  settings are read once; the message list is re-read for each node that
  replays it. Pending advice reaches the next prompt-composing node, never
  OUTPUT.
- **`CheckpointReplay`** — a resumed run's recorded prefix: each node the
  interrupted run completed gets its recorded output and routing verdicts back
  instead of running again. INPUT and OUTPUT always run live. A record naming
  another node stops the resume as `GraphChanged`.
- **`LiveNodeStep`** — one node run live: its executor's states are forwarded and
  mirrored into the run record, its console lines are stamped, and its duration
  is recorded. The tree's ledger is charged for it — but not again for INPUT and
  OUTPUT on a resumed attempt — and a soft ceiling crossing is announced. A node
  that parks the run or throws ends the walk.

### 3.1. Node types

| `NodeType`         | Purpose                                                                                       |
|--------------------|-----------------------------------------------------------------------------------------------|
| `INPUT`            | Entry point. Echoes the user's original message downstream. Exactly one per graph.            |
| `LITE_RT`          | On-device LLM call via LiteRT-LM. Streams tokens as `Flow<String>`.                           |
| `CLOUD`            | Cloud LLM call. Provider (OpenAI / Anthropic / Google / DeepSeek / OpenRouter / Groq / Ollama / OpenAI-compatible server) selected by param. |
| `OUTPUT`           | Final answer to the user. Optionally wraps upstream text with a system prompt.                |
| `SUMMARY`          | Condenses tool results / multi-turn output into a single message.                             |
| `INTENT_ROUTER`    | Routes execution down one branch based on classified intent.                                  |
| `DECOMPOSITION`    | Splits a complex task into ordered subtasks; feeds them into a downstream queue.              |
| `EVALUATION`       | Scores or critiques an intermediate result; can short-circuit the graph.                      |
| `CLARIFICATION`    | Asks the user a follow-up question and suspends the pipeline until they answer.               |
| `TOOL`             | Invokes an AppFunctions or MCP tool. Gated by `ToolRisk` (see §4.2).                          |
| `IF_CONDITION`     | Boolean branch on a condition evaluated against the running context.                          |
| `QUEUE_PROCESSOR`  | Drains the priority task queue produced by `DECOMPOSITION`, one item per iteration.           |
| `PIPELINE`         | Runs another pipeline as a sub-step (composition). Names its callee by `targetPipelineId`; nested run tree, shared step budget, and resume across the boundary (see §6.1). |
| `SKILL`            | Runs a reusable skill (instruction + tool allowlist + context) as an inference step. References a skill by `skillId`; `$TOOLS` is scoped to the allowlist, enforced at the executor (see §4.2). |

Two of these — `PIPELINE` and `SKILL` — **reference another entity by
id** (a target pipeline / a skill) rather than carrying their behaviour
inline. The single-graph `PipelineGraph.validate()` flags only an unset
reference; the cross-entity checks (dangling target, reference cycle,
nesting depth) live in `PipelineCompositionValidator`, run by
`SavePipelineUseCase` before a graph can be persisted.

### 3.2. `NodeContextBuilder` and the fixed block order

Every node receives an **assembled input**, not the raw text of the
previous node. `NodeContextBuilder` is the single source of truth for
that format. Each enabled block is wrapped in a `--- <Block Name> ---`
header; blocks are concatenated in this **fixed order** regardless of
which subset is enabled:

1. `--- Original Task ---` — the user message that started the current
   run.
2. `--- Chat History ---` — numbered conversation history with
   `USER`/`AGENT`/`SYSTEM` roles (`SYSTEM` rows carry the tool observations
   recorded earlier in the chat).
3. `--- Long-Term Memory ---` — semantic-retrieval hits over past
   memory chunks. A vector search ranks chunks by cosine similarity;
   `MemoryReranker` then filters the pool by that similarity and re-scores
   the survivors (an additive freshness bonus plus a pinned boost),
   collapsing near-duplicates before the top-K hits are injected. The search key comes from
   `MemoryRetrievalQueryResolver`: the run prompt for interactive runs,
   and for background ones (trigger / schedule / tile) the pipeline's
   declared `memoryRetrievalQuery`, then this node's own input, then the
   prompt. Retrieval still runs at most once per run — the first
   memory-enabled node fixes the key for the rest of the run tree.
4. `--- Tool Results ---` — outputs of every tool invocation made
   during the current run.
5. `--- Previous Node Output ---` — the text produced by the
   immediately upstream node.

The order is **not** an implementation detail. It is fixed for two
reasons:

- **Prompt cache stability.** Downstream LLMs (Anthropic, OpenAI, the
  local LiteRT runtime) hash the prefix to reuse cache. Reordering
  blocks between runs would invalidate that cache.
- **Position sensitivity.** LLMs respond best when the payload of the
  current iteration sits closest to the generation point, so
  `Previous Node Output` is always last.

An enabled block with no data does not produce an empty header — the
block is simply skipped. If no enabled block has content, the builder
returns an empty string.

The three list blocks (chat history, memory, tool results) render each
entry through `ChatTranscript` (`domain/prompt/`): an entry's first line
carries its number and label, and every further line of its content is
indented. A line starting in the first column is therefore always a real
entry — stored content, a tool result above all, cannot open a turn, an
entry or a `--- Block ---` header of its own. The extraction and history
compression transcripts use the same rule. *Original Task* and
*Previous Node Output* are single payloads and are passed as written.

### 3.3. `NodeContextConfig` flags

`NodeContextConfig` is a data class of five booleans, one per block:

| Flag             | Includes                                                                     |
|------------------|------------------------------------------------------------------------------|
| `originalTask`   | The user message that started the current pipeline run.                      |
| `chatHistory`    | Numbered messages from the active chat session (`USER` / `AGENT`).           |
| `longTermMemory` | Memory chunks retrieved by semantic search against the original task.        |
| `toolResults`    | All `toolName: output` snapshots accumulated during this run.                |
| `nodeInput`      | The text produced by the previous node in the chain.                         |

Recommended defaults per node type (`NodeContextConfig.defaultForType`):

- `INPUT`, `IF_CONDITION`, `PIPELINE` → `nodeInput` only (control flow /
  the sub-pipeline gets the node input as its prompt).
- `LITE_RT`, `CLARIFICATION`, `QUEUE_PROCESSOR`, `DECOMPOSITION`, `SKILL`
  → `nodeInput + originalTask` (minimum context for a small model).
- `CLOUD`, `INTENT_ROUTER` → `nodeInput + originalTask + chatHistory`
  (large context window, history is cheap).
- `TOOL` → `nodeInput` only (the tool just needs its arguments).
- `SUMMARY`, `EVALUATION`
  → `nodeInput + originalTask + toolResults` (aggregation).
- `OUTPUT` → all five flags (final answer should see everything).

For `SKILL` this per-type default is only the fallback for a node with no
skill resolved yet; once a skill is picked, the node seeds its context from
the skill's own `contextConfig` (overridable per toggle).

### 3.4. Validation rules

`PipelineGraph.validate()` enforces graph-level invariants before the
engine accepts a graph for execution:

- Exactly one `INPUT` node and at least one `OUTPUT` node.
- No cycles; the graph must be a DAG.
- Every connection refers to existing source and target node ids.
- Nodes for which `NodeModel.usesContextConfig() == true` must have at
  least one flag enabled — an empty config would feed the executor
  nothing to work with.
- Nodes that ignore the config (`INPUT`, `IF_CONDITION`,
  `QUEUE_PROCESSOR`, and `OUTPUT` when it has no `systemPrompt`) are
  exempt from the empty-config rule — they always forward upstream
  text verbatim.

System prompts on LLM-driven nodes can contain `$KEY` placeholders. The
`PromptTemplateEngine` substitutes them on every render via Hilt-bound
`PromptVariableProvider` instances. Built-in keys: `$DATE`, `$TIME`,
`$TOOLS`, `$MODEL`, `$MEMORY_SUMMARY`, `$LANG`, `$LOCATION`, `$USER`,
`$DEVICE`. Unknown placeholders are kept
verbatim and logged as a warning. See
[`docs/extending.md`](extending.md) for the recipe to add new
variables.

### 3.5. Structured-output reliability gate

A small on-device model does not always emit the exact shape a structured
node needs — a router key, a `True`/`False` verdict, a JSON array of
subtasks, a tool-call envelope. Rather than parse loosely and silently fork
on a malformed reply, every LLM-driven consumer routes its output through a
single domain component, `StructuredOutputGate`
(`domain/engine/structured/`). The gate is pure Kotlin — it knows nothing
about LiteRT, Koog, the console, or metrics; it talks to the model through
a `StructuredInferenceClient` seam (carrying an optional sampling
`temperature`, which `generateResponseStream` does not expose) and reports
repairs through a `RepairListener`.

The gate validates against one of two shapes:

- **`runJson<T>`** — deserialize a JSON object or array with
  `kotlinx.serialization`. `JsonPayloadExtractor` first pulls the payload
  out of fenced, bare, or prose-embedded output (object **or** array), so a
  model that wraps its JSON in chatter still validates.
- **`runToken`** — constrain the reply to one of an allowed token set (e.g.
  `True`/`False`; `Pass`/`Retry`/`Fail`; the node's own outgoing router
  keys).

On a malformed reply the gate runs a **repair loop**: it hands the model
back its own invalid output plus the validation error and asks it to
correct itself, at a lowered, deterministic-leaning sampling temperature
(`REPAIR_TEMPERATURE`) on the device. A cloud model gets no temperature on a
repair, only its provider's default: Claude 4.7 and later answer any other
temperature with an error, which would fail the repair itself. The number of attempts is the
**Settings → max repairs** budget (`structuredOutputMaxRepairs`, default 2,
range 0–4). The loop ends in `GateResult.Success(value, repairs)` or
`GateResult.Failed(lastRaw, lastError, repairs)`.

```mermaid
flowchart TD
    Node[Structured node] --> Infer[Inference<br/>StructuredInferenceClient]
    Infer --> Extract[Extract payload<br/>JsonPayloadExtractor]
    Extract --> Validate{Valid shape?}
    Validate -->|yes| Success[GateResult.Success]
    Validate -->|no| Budget{repairs left?}
    Budget -->|yes| Repair[Repair re-inference<br/>invalid output + error<br/>at REPAIR_TEMPERATURE on device]
    Repair -->|RepairListener: console + metric| Infer
    Budget -->|no| Failed[GateResult.Failed]
```

The gate never decides what a failure *means* — that **Failed policy** is
the consumer's, and each failure is now observable instead of silent:

| Consumer (node)         | Expected shape              | On `Failed`                                                        |
|-------------------------|-----------------------------|-------------------------------------------------------------------|
| `IF_CONDITION`          | `True` / `False` token      | Keep the default branch; emit a console error, count the repairs. |
| `INTENT_ROUTER`         | a routing key (edge labels) | Keep the default branch; console error + repair count.            |
| `EVALUATION`            | `Pass` / `Retry` / `Fail`   | Default port; console error + repair count.                       |
| `DECOMPOSITION`         | JSON array of subtasks      | **Fail the run** — a corrupted subtask list is worse than stopping.|
| `TOOL`                  | `{tool, arguments}` / args  | Fall back to the previous error-observation path.                 |
| Memory: question first  | `PERSONAL` / `TASK` token   | Count as "no" — a wrong "yes" writes to long-term memory.         |
| Memory auto-extraction  | `{type, text}` array        | Honour the best-effort (zero-result) contract.                    |

Repairs are an internal node mechanic: they consume the node's repair
budget, **never** pipeline steps. Each attempt surfaces on the console as a
muted `RUNTIME` warning (`Output repair 1/2 for node <name>`) and bumps the
per-node counter in `AgentMetrics.repairAttemptsPerNode`.

A structured node may run its gate against a **cloud** provider instead of
the on-device model — see §4.4.

### 3.6. Chat-history compression

A long conversation eventually overflows the on-device context window and
crowds out memory and tool results. When a session's verbatim history
exceeds a token budget, the messages older than a live window of recent
turns are replaced by a model-written summary.

The split is decided by a pure planner, `ChatHistoryWindowPlanner`
(`domain/engine`), which returns a `ChatHistoryView(earlierSummary,
liveWindow, droppedUncoveredCount, truncatedWithoutSummary)`:

- **Below budget, or disabled** → the full history passes through unchanged.
- **Over budget, summary available** → the summary stands in for the older
  turns, and the remainder is bounded to the last *N* messages (the
  **live window**, by message count — not tokens).
- **Over budget, no summary yet** → the history is gracefully truncated to
  the live window and the fact is flagged (`truncatedWithoutSummary`).

The summary is produced off the active-run path by
`CompressChatHistoryUseCase`, driven by `ChatHistoryCompressionCoordinator`
— a debounced, agent-busy-gated background service modelled on the memory
auto-extraction coordinator, so summarisation never competes with a live
run for the single inference engine. It is **incremental**: each pass folds
the prior summary plus only the newly-aged-out tail (tracked by a
`coveredMessageCount` cursor), never re-summarising everything. Summaries
live in a dedicated `chat_history_summaries` table (one row per session,
`ON DELETE CASCADE` from `chat_sessions`).

At run time the engine resolves the view only for nodes whose context
includes chat history. The cached summary and the compression settings are
read once per run (safe — the background compressor is gated off while a
pipeline is active), but the live message list is re-read **fresh for every
node**, because history grows mid-run (tool observations are persisted as
non-final messages). `NodeContextBuilder` renders the summary as an
`--- Earlier conversation (summarized) ---` block in the chat-history slot,
immediately before the verbatim `--- Chat History ---` block (the fixed
block order of §3.2 is preserved). The first time compression changes what
a run sees, a single `HistoryCompression` console event is emitted under the
`MEMORY` source.

### 3.7. Multimodal image delivery

A user message may carry one image attachment (stored as in §5.2). Its journey
into a run is deliberately narrow so the rest of the engine stays text-only:

1. **Resolve.** When `TaskQueueManagerImpl` starts a fresh run, it turns the
   message's `MessageAttachment` into an `EngineImageInput` — the absolute path
   of the stored JPEG (resolved through `AttachmentStore`) plus its pixel size
   and byte size — and threads it into `GraphExecutionEngine.invoke(...)`. A
   resumed run never re-delivers (it replays a trace), so `imageInput` is `null`
   there.
2. **Announce.** At run start the engine emits one `Image input: W×H, N KB`
   console line (`SystemMessage`).
3. **Deliver to exactly one node, anywhere in the tree.** Delivery state is a
   tree-shared `RunImageDelivery` holder (mirroring the shared `RunBudgetLedger`).
   It is part of the run tree's `RunTreeContext`, which every node receives in
   `ExecutionScope.run` and a `PIPELINE` node hands whole to its sub-pipeline's
   engine invocation. The engine hands the image to the **first
   `LITE_RT` node whose context includes the original task** in execution order
   *across the whole run tree* — including a node nested inside a sub-pipeline —
   via `ExecutionScope.imagePath`, then marks the holder consumed. Every other
   node, and every `CLOUD` node, sees `null`. This realises the contract *"the
   attachment belongs to the user prompt; the graph carries text"* even for the
   composed (sub-pipeline) showcase pipelines.
4. **Infer.** `LiteRtNodeExecutor` loads the model in vision mode
   (`LoadModelUseCase(requireVision = true)`, which re-initialises the LiteRT
   engine with a vision backend only when needed) and calls
   `generateResponseStream(prompt, imagePath = …)`, which sends a multimodal
   `Contents(image, text)` to LiteRT-LM.

**Capability and privacy guards.** The LiteRT runtime exposes no vision-capability
probe, so `LocalModel.supportsVision` is a manual per-model flag (Models screen
toggle, default `false`). Before an image run is enqueued — from the composer
(`ChatHomeViewModel`) or the share target (`LaunchSharePipelineUseCase`) —
`CheckImageAttachmentUseCase` runs the pre-flight on `ResolveEntryInferenceUseCase`,
which classifies the bound
pipeline the same way the engine delivers: `CLOUD` when the run starts on a cloud
node, `LOCAL` when a **vision sink** (a `LITE_RT` node carrying the original task)
is reachable from `INPUT` — **recursing into `PIPELINE` nodes' sub-graphs**, since
the engine forwards the image there — else `NONE`. The three guards, in order, are: `CLOUD`
→ blocked (attachments never leave the device); active model not vision-capable →
blocked; `NONE` (no reachable vision sink) → blocked. The composer keeps the draft
and shows the reason; a blocked share stores nothing and says why. Every file that
starts runs is in `ImageAttachmentEntryCensusTest`, so a new image entry cannot skip
the pre-flight unnoticed. Branch-dependent routing can still take a path that skips
the sink even when one exists; the engine emits an *"Image not used"* console note
in that case rather than letting the earlier `Image input` line imply otherwise.
`CloudLlmNodeExecutor` structurally ignores `ExecutionScope.imagePath`, so an
image can never reach a cloud provider.

### 3.8. Per-model performance samples

Distinct from `MetricsRepository` — which holds **session-scoped, process-local**
figures not keyed by model — per-model performance is **persisted** so the Models
screen can show rolling averages and a benchmark result that survive process
death.

1. **Measure.** `LiteRtNodeExecutor` times every on-device generation through the
   shared `StreamInferenceMeter`: it captures **time-to-first-token** from the
   start of stream consumption (after model load) to the first emitted token,
   **decode speed** over the first-to-last-token window, and **peak native heap**
   sampled at a throttled (~150 ms) cadence across the window via the domain
   `NativeMemorySampler` seam (data impl reads `Debug.getNativeHeapAllocatedSize()`
   — cheap and unthrottled, unlike PSS). The meter folds into a sample via
   `ModelPerformanceSample.fromTimings(...)`; the benchmark drives the *same* meter,
   so the two measure identically.
2. **Record.** It writes one `ModelPerformanceSample` through
   `ModelPerformanceRepository` into the `model_performance_samples` table,
   **keyed by the engine's concrete loaded path** (robust to the blank "Active
   model" sentinel). Recording is best-effort at the repository boundary (a write
   failure never reaches the run) and is skipped for a generation that produced no
   tokens. Each insert trims the model's rows to `RETENTION_PER_MODEL` in one
   transaction so the table stays bounded; removing a model drops its samples
   (`deleteForModel`, wired into `LocalModelRepository`) since they carry no
   foreign key.
3. **Aggregate.** `GetModelPerformanceUseCase` folds the most recent
   `PerformanceConstants.SAMPLE_WINDOW` rows for the active model into a
   `ModelPerformanceSummary` (mean TTFT, mean decode, worst-case peak) **on the
   fly** — no precomputed aggregate table. Degenerate runs (a blank generation with
   no tokens, or a single-token generation with no decode window) are excluded from
   the metric means so they can't drag the displayed figures down, while the sample
   count still reflects the window. `ModelsViewModel` exposes the summary to the card.
4. **Benchmark.** `RunBenchmarkUseCase` reuses the same `StreamInferenceMeter` for a
   controlled run: it refuses while the engine is busy (`TaskQueueManager`'s global
   state) — **re-checking after the warm-up**, since a background run may have
   started during it — runs a fixed prompt (`DefaultPrompts.BENCHMARK_PROMPT`) as a
   warm-up plus a measured pass, persists the measured sample (`isBenchmark = true`),
   and returns a `BenchmarkReport` for the inline one-shot view. It is foreground-only
   and shares the engine's generation mutex, so it can never interleave with a real run.

Peak memory is **process-wide and approximate** (it excludes the model's mmap'd
pages and reads low under ZRAM); this caveat is carried verbatim into the UI and
the shared text so the figure is never presented as the model's exact footprint.

### 3.9. Model discovery (Hugging Face)

Discovering models is a **read-only data flow** that lets the user browse the
curated `litert-community` organisation on the Hugging Face Hub and hand a chosen
file to the existing download path — no new download mechanism.

1. **Fetch.** `HuggingFaceModelApi` (data layer) issues the Hub calls on raw
   OkHttp (the project has no Retrofit; the model downloader uses raw OkHttp too)
   and decodes with `kotlinx.serialization`: `GET /api/models?author=litert-community&full=true`
   for the list/search and `GET /api/models/{repoId}?blobs=true` for the per-file
   detail (the `blobs` flag is what carries file sizes). The Hub host is injected
   (`@HuggingFaceBaseUrl`) so tests point the client at a mock server. No token is
   sent — the listing and metadata are public even for gated repos; only the file
   *download* needs one.
2. **Map.** The pure `HuggingFaceModelMapper` projects the DTOs onto the domain
   `DiscoverableModelSummary` / `DiscoverableModelDetail`: it parses the licence
   (model-card front-matter, falling back to the `license:` tag), interprets the
   polymorphic `gated` field (`false` vs `"auto"`/`"manual"`), filters to
   engine-compatible `.litertlm` siblings and builds each file's `resolve` URL.
3. **Enrich + wrap.** `ModelDiscoveryRepositoryImpl` stamps each detail file's
   "already installed" flag from `LocalModelRepository.isInstalled` — a
   registered model whose file is on disk; a row whose file is gone, as a
   restore leaves for a model it did not bring, is offered again — drops repos
   with no `.litertlm` file, and converts success/failure into a `Result` (the
   suspend network calls re-throw `CancellationException` from a dedicated first
   catch before mapping other failures — never `runCatching`). `SearchDiscoverableModelsUseCase`
   / `GetDiscoverableModelDetailUseCase` expose it to the `DiscoverViewModel` /
   `DiscoverDetailViewModel`, which only call the Hub in response to a user action
   (open, search, refresh, open-card).
4. **Install.** `InstallDiscoveredModelUseCase` is the bridge back to the existing
   path: it streams the chosen file through `ModelDownloadManager.downloadModel`
   (with the stored Hugging Face token) and, on `DownloadState.Success`, registers
   a `LocalModel` carrying the **Hub-reported size**. The detail screen gates each
   install behind a licence-confirmation dialog; a 401/403 download refusal is
   surfaced as an access-gated hint. The discovery feature therefore adds a
   *catalogue* surface on top of the unchanged download/registration machinery.

### 3.10. Voice input (audio transcription)

Voice input is **transcription, not an audio pipeline**: the audio is turned
into text *before* a run starts, so the graph itself stays text-only — the
deliberate counterpart to the image contract in §3.7 (an image rides the user
message into one node; audio never enters the graph at all).

1. **Capture.** The composer records a clip through `AudioRecorder` (data impl
   `AudioRecorderImpl`) as canonical **16 kHz mono WAV** — a hand-written
   `WavHeader` wraps the PCM so the engine receives a well-formed file — or the
   user picks an existing clip. Either way the bytes land as a temporary file in
   the audio cache via `AudioCaptureStore` (impl `AudioCaptureStoreImpl`, rooted
   at `cacheDir/audio/`). Recording shows a live timer and auto-stops at
   `audioMaxDurationSec` (DataStore, default 30 s, sized to the model's audio
   window).
2. **Transcribe before the graph.** `TranscribeAudioUseCase` loads the active
   model in audio mode (`LoadModelUseCase(requireAudio = true)`) and calls the
   engine's `transcribe(...)`, which sends a `Content.AudioFile` to LiteRT-LM
   (the engine is initialised with `enableAudio`). This runs entirely outside
   `GraphExecutionEngine` — the transcript is the only thing that reaches the
   pipeline, as ordinary editable text dropped into the input field.
3. **Capability and guards.** As with vision, the runtime exposes no probe, so
   `LocalModel.supportsAudio` is a **manual per-model flag** (Models screen
   *Audio support* toggle, default `false`, schema v40→v41 `MIGRATION_40_41`).
   Three conditions each surface a calm, non-blocking notice instead of failing:
   a text-only active model, a denied `RECORD_AUDIO` permission, or a busy
   engine — transcription **shares the single generation mutex** with the agent,
   so it waits its turn rather than interrupting a run.
4. **Cleanup.** The clip is **deleted as soon as transcription succeeds**; only
   the text survives. The audio bytes are never persisted in the database and
   never travel the graph (see [`SECURITY.md`](../SECURITY.md), *Message
   attachments*).

---

### 3.11. Checking a finished run

A run records what it ran with (§3: the run header, `NodeInference`, `model_calls`).
The check of a finished run lives in `domain/verification/` and repeats **only the
recorded on-device model calls** — never the graph, a tool or a cloud model.

```mermaid
flowchart LR
    Record[("pipeline_runs · trace_steps · model_calls")] -. reads .-> Tree["ReadRecordedRunTreeUseCase<br/>RecordedRunTree"]
    Tree --> Plan["PlanRunVerificationUseCase<br/>record only"]
    Plan -- "Available(plan)" --> Verify["VerifyRunUseCase<br/>repeat each call"]
    Plan -. reads .-> Registry[("local_models<br/>checksum + stamp")]
    Plan -. "engine version" .-> Env["RunEnvironment<br/>LiteRT-LM of this build"]
    Verify --> Load["LoadModelUseCase"]
    Verify --> Engine["LlmInferenceEngine<br/>recorded prompt · sampler · seed"]
    Tree --> Digest["RunDigest<br/>SHA-256 chain"]
    Tree --> Export["ExportRunTraceUseCase<br/>JSON document"]
    Digest --> Export
    Again["PlanRunAgainWithSeedUseCase"] -- "RunAgainRequest" --> Queue["AgentTask.samplingOverride<br/>→ engine → run header"]
```

Every reader of a finished run as a whole goes through one reading of it:
`ReadRecordedRunTreeUseCase` returns the root run, its sub-pipeline runs and each
run's trace in `seq` order as a `RecordedRunTree`, which places a sub-pipeline run
under the `PIPELINE` visit that started it — the visit of a `PIPELINE` node that
failed and wrote no record included. The check, the digest and the export all walk
it, so they cannot disagree about the shape of a run.

1. **Plan.** `PlanRunVerificationUseCase` reads the run tree, its traces, the model
   registry, the generation settings and the engine version of this build
   (`RunEnvironment`), and loads nothing. It refuses a run that is still going
   (`Busy`), one recorded before seeds (`PreVersion`), one with no on-device call
   (`NoLocalCalls`), and — naming both values — one whose header holds another
   LiteRT-LM version (equal answers are measured only within one version; checked
   first, since no setting changes it), a model file that is gone, unhashed or
   replaced, or a backend or GPU window that differs from what the next load would
   use (`Mismatch`). Otherwise it lists every node visit in
   run order, sub-pipelines in place, each either repeated or not with its reason
   (`RunReproducibilityPolicy`: tool, cloud, no model call, NPU, image, model not
   recorded).
2. **Repeat.** `VerifyRunUseCase` loads the file each call ran on, checks the
   engine against the call — file, the backend it actually runs on, the GPU window —
   sends the recorded prompt with the recorded sampler and seed, and compares the
   answer's SHA-256 with the recorded one. The engine is checked again after the
   call, so a run that loads another model in between stops the check instead of
   letting it compare on the wrong file. Calls are repeated from their own
   prompts, so a difference in one node does not affect the next.
3. **No tool, ever.** The package depends only on the record, the registry, the
   loader and the engine; `VerificationToolIsolationKonsistTest` refuses any other
   constructor dependency and any mention of a tool, an executor or the graph
   engine, and `RunVerificationGoldenTest` runs the check on a real run with the
   tool catalogue set to fail on any call.
4. **Digest.** `RunDigest` chains SHA-256 over a finished run's content records in
   `seq` order — each node's input and output hashes, each on-device call's prompt
   and output hashes, each cloud call's provider and model — with every field
   length-prefixed and the scheme tag `knotwork-digest-v1` first. A sub-pipeline's
   digest is folded into the record of its `PIPELINE` visit. Times, durations, ids,
   seeds, the sampler, the model file and console lines stay out, so a repeat with
   the same content has the same digest. It is computed when read, never stored;
   a run still going or recorded before headers has none.
5. **Export.** `ExportRunTraceUseCase` renders a finished run through
   `BuildRunTraceExportUseCase`: one JSON document with the header, every record of
   every run in tree order — full prompts and outputs with their hashes, the seed
   and sampler, the model file's name and SHA-256 — and the digest with its scheme.
   It is built before the export surface opens, so the surface can show its size.
   The path imports no network client (`RunTraceExportNoNetworkKonsistTest`).
6. **Start again with the seed.** `PlanRunAgainWithSeedUseCase` offers a finished
   chat or share run without an image whose pipeline still exists, and returns the
   run's message, pipeline, seed and sampler. The new run carries them as
   `AgentTask.samplingOverride`; the queue hands them to the engine, whose
   `RunHeaders.fresh` takes them instead of a fresh seed and the current sampler —
   unless the run already has a header, as a resumed one does. Everything else is
   read again: it is a new run on today's inputs.
7. **In the console.** `ChatHomeRunDelegate` follows the console's run — the
   session's active root run, else its latest — and re-describes it through
   `DescribeRunUseCase` whenever the run's status or the backend and window the
   next load would use change, so a mismatch appears and clears as the user fixes
   it. The catalog's `RunHeaderStrip` draws it in a slot of `ConsolePane` between
   the handle and the tabs; the check runs in `VerificationSheet`, whose frames
   `VerificationProgress` folds from `VerifyRunUseCase`'s events. Each node's input
   and output hash on the Traces and Vars tabs comes from `RunWalk` for a live run
   and from the trace record for a replayed one — the same function, so the chips
   agree. Share and save reuse the journal exports' delegate and handlers.

## 4. Integrations

### 4.1. LiteRT-LM (on-device inference)

`LiteRtRepository` is the contract between the agent and the on-device
model:

```kotlin
interface LiteRtRepository {
    suspend fun loadModel(modelPath: String): Result<Unit>
    fun generate(prompt: String): Flow<String>
    suspend fun unloadModel()
    val isModelLoaded: StateFlow<Boolean>
}
```

Rules the implementation guarantees:

- Model loading runs on `Dispatchers.IO` inside a coroutine. The native
  handle is held by a `ModelSession` wrapper.
- Inference is exposed as a **token-streaming** `Flow<String>` — UI and
  the orchestrator can render partial output as it arrives.
- A `Mutex` gates inference. Concurrent calls to `generate(...)` are
  serialized so the native session is never accessed from two
  coroutines at once.
- `ModelSession.close()` is called from `ViewModel.onCleared()` and
  from the foreground service's `onDestroy()` to release native memory
  and avoid OOM.
- Memory usage is logged with `Timber.d` before and after model load
  so that regressions show up immediately in logcat.

### 4.2. AppFunctions Jetpack (tool calling)

The agent talks to AppFunctions in two directions:

- **Caller-side** — the agent invokes AppFunctions exposed by *other*
  apps. `LocalAppFunctionManager` discovers them through
  `AppFunctionManager.searchAppFunctions(...)` and `ToolRepositoryImpl`
  merges the result into the visible tool catalogue (alongside built-ins
  and MCP tools). AppFunctions are keyed by their qualified name
  (`"${packageName}/${id}"`) so identical ids exposed by different
  packages can coexist. Dispatch goes through
  `LocalAppFunctionManager.invokeByName(...)`, which encodes arguments via
  `AppFunctionDataCodec`, calls
  `AppFunctionManager.executeAppFunction(...)`, and renders the response
  back into a flat JSON string for the agent's observation log. There is
  no longer any `intentionally not included` gating — discovered
  AppFunctions are first-class tools. On a stock device this path
  discovers nothing, and the reason is the **caller** side rather than
  the publisher side: any app may publish AppFunctions, but discovering
  and executing them requires `EXECUTE_APP_FUNCTIONS`, which Android 16
  declares `internal|privileged` and grants to privileged system apps
  only. An app installed from a store cannot hold it, so the catalogue
  the user sees is built-ins plus MCP. Android 16 also carries a second,
  flag-gated declaration of the same permission at `normal` — behind a
  device allowlist and explicit user approval — so this is a door
  designed to open; it is not what ships today.
- **Callee-side** — the agent exposes a curated set of read-only
  built-ins to *other* apps, on Android 16 and later. Every published
  function is declared on one entry point,
  `data/tools/local/appfunctions/AgentAppFunctionService`: an abstract
  `androidx.appfunctions.AppFunctionService` annotated
  `@AppFunctionServiceEntryPoint` and `@AndroidEntryPoint`. The
  AppFunctions compiler generates the concrete `KnotworkAppFunctionService`
  with its dispatch and writes the inventory to the generated
  `knotwork_app_functions.xml` asset; the manifest registers that service,
  guarded by `BIND_APP_FUNCTION_SERVICE`, and names the inventory
  (`AppFunctionServiceManifestGuardTest` keeps the three in step). Each
  `@AppFunctionDeclaration` delegates to a Hilt-injected class, so the callee path
  shares caches and rate limits with the caller path. The one published
  function is `search`, whose body is `SearchAppFunction`, a thin shell over
  the built-in `search_tool` (READ_ONLY). Because it calls `SearchTool` directly, the checks
  `ToolRepositoryImpl` makes — the per-tool switch among them — do not
  run on this path; the *Block network from local model* refusal does,
  because it lives in `SearchTool` itself. Anything a callee must not be
  able to bypass belongs there rather than in the repository.
  `schedule_task` and `delegate_task` are intentionally
  **not** exposed: scheduling a `WorkManager` job or burning the user's
  cloud API quota on behalf of a third-party caller would violate the
  user's expectation of agency.

Caveat: when the entry point's package path contains a Kotlin soft keyword
(`data`, `value`, …), the AppFunctions compiler bakes Kotlin
source-level escaping into the generated wire id. The `search` id
therefore embeds literal backticks around `data`:
`` app.knotwork.android.`data`.tools.local.appfunctions.AgentAppFunctionService#search ``
External callers must pass the backticks verbatim. The
end-to-end test (`AppFunctionsEndToEndTest.SEARCH_TOOL_ID`) and the
`:tools-probe` `MainActivity` constant are the source-of-truth literals.

Every tool — built-in, discovered AppFunction, or MCP — carries an
effective
[`ToolRisk`](../app/src/main/java/app/knotwork/android/domain/models/ToolRisk.kt):

```kotlin
enum class ToolRisk { READ_ONLY, SENSITIVE, DESTRUCTIVE }
```

`AgentTool.risk` is informational on the model itself. The single source
of truth for HITL decisions is `ToolRepository.getRisk(name)`, which
merges three layers:

1. **Built-in tools** carry hard-coded constants set in
   `ToolRepositoryImpl.getBuiltinTools()`: `search_tool` → `READ_ONLY`,
   `schedule_task` → `SENSITIVE`, `delegate_task` → `SENSITIVE`.
2. **Discovered AppFunctions** (from `LocalAppFunctionManager`) default
   to `SENSITIVE` because the platform `AppFunctionManager` metadata
   gives no trustworthy signal about side effects. Users can override
   per-tool through
   `ToolSettings.setToolRiskOverride(toolKey, risk)`,
   which writes into the `toolRiskOverrides` flow persisted
   under DataStore key `app_function_risk_overrides`. The override
   always wins over the conservative default.
3. **MCP tools** also default to `SENSITIVE`, and take the override from
   the same map — keyed per server by the tool's
   `mcp:<sha8(serverUrl)>:<toolName>` id rather than its bare name, so
   two servers advertising the same `create_issue` stay independent
   decisions. The key is the one of the server that **serves** the name
   (§4.3), the same server the call is sent to. The override is the
   **user's** voice, never the server's:
   MCP's `readOnlyHint` / `destructiveHint` annotations are deliberately
   not consulted, because a remote server that could declare its own
   tools read-only could walk straight past this gate.

HITL contract (live):

- Before dispatching a tool, `ToolInvocationGate` (shared by the `TOOL` and
  `SKILL` executors) resolves the tool's risk through
  `ToolRepository.getRisk(name)` and asks
  `ToolApprovalPolicy.requiresApproval(risk)` whether the call must wait —
  ORed with the node's own `alwaysConfirm` switch, which can only add a
  prompt:
  - `DESTRUCTIVE` — asks under every policy (`All`, `Sensitive +`, `Never`).
    The only control that removes the prompt is *Block destructive tools*,
    which refuses the call before the gate instead of running it.
  - `SENSITIVE` — asks unless the policy is `Never`.
  - `READ_ONLY` — asks only under `All`.
  - A call that must wait emits
    `AgentOrchestratorState.WaitingForApproval(toolName, args, risk, requestId, context)`
    and suspends on a `CompletableDeferred` registered for that one request
    until the user resolves it via the chat console row, the system
    notification action, or the configured timeout.
- `WaitingForApproval` carries the resolved `risk` so the chat console
  can render a coloured risk chip (`READ` / `SENS` / `DEST`) next to the
  tool name without re-resolving.
- `context` is what the run was asked to do, for the approval surfaces to
  show next to the call. `ResolveApprovalRequestContextUseCase` resolves it
  once per raised gate: the executing run is walked up to the **root** of its
  tree (a sub-pipeline's own input is not the user's request), the root's
  recorded prompt becomes the request — made one display-safe line and
  clamped — and a trigger's run is named through the trigger journal. The
  state and both notifications carry the same value. The parked record keeps
  no copy: the notification re-post and the restored chat card resolve it
  again from the record's run id, since the root run keeps its prompt while
  it waits. The lookup is best-effort — a failure leaves `context` empty and
  never fails the gate. The chat card shows it above the call; the
  notification appends it as the last line of the expanded text, outside the
  argument budget that decides whether Approve is offered there. Both read
  one label rule (`HitlRequestContext.label` in `:catalog`).
- The notification fallback (`ApprovalNotificationManager`) uses two
  `IMPORTANCE_HIGH` channels: `AgentApprovalChannel` for `SENSITIVE` /
  opt-in `READ_ONLY` and `AgentApprovalDestructiveChannel` for
  `DESTRUCTIVE`, with distinct icon and title so the destructive prompt
  is recognisable at a glance in the system shade.
- Its **Approve** action requires an unlocked device
  (`setAuthenticationRequired`); Deny does not. Every notification that
  carries user or model text — approval, clarification, background-run
  result — sets a title-only public version (`lockScreenVersion`), which is
  what Android shows where it hides sensitive content.
  `NotificationLockScreenGuardTest` refuses a notification builder without
  one unless the file is listed with the reason its text is safe there.

### 4.3. Model Context Protocol (MCP)

External tool servers are integrated through MCP clients in
`data/mcp/` (`KoogMcpClient`, `McpClient`). Live connections have a
single owner: the `@Singleton` `McpConnectionPool`, keyed by server URL,
holding one client per server together with the config it was connected
with (so an edited auth tier or transport actually reconnects instead of
lingering on stale credentials). Both consumers share it —
`McpServerRepositoryImpl`, which owns the Tools screen's TTL-cached tool
list and connection-status flows, and `ToolRepositoryImpl`, which routes
the agent's real calls. That sharing is load-bearing: while each kept its
own pool, the health indicator could describe a session the next tool
call would not use, so the screen read "ok" against a session that was
already dead for execution. Connections are **lazy**: they open on first
use and stay in the pool between runs, until the server's settings change,
the server is removed or loading its tool list fails. A Streamable HTTP
server may close a session at any time and then answers its id with `404`;
the pool replaces that connection and repeats the request once, which
cannot double a side effect because the server refused the request unrun.
The pool's lock is per server
URL and is held only across connect / invalidate, never while a caller
uses the client — an MCP tool call can run for a minute, and serialising
concurrent calls behind the connect lock would be a silent throughput
regression. Every MCP call is wrapped in a
`try`/`catch` that re-throws `CancellationException` from a dedicated
first catch clause before mapping any other failure to a
`ToolResult.Error` — so cooperative cancellation propagates cleanly and
raw exceptions never reach the presentation layer. `runCatching` is
never used around these suspending calls (it would swallow
cancellation; see [`docs/api-conventions.md`](api-conventions.md) §
Model Context Protocol).

**One server per name.** Which server answers a tool name is decided by one
rule, [`McpToolRouting`](../app/src/main/java/app/knotwork/android/domain/services/McpToolRouting.kt),
read by the agent's catalogue (`getAvailableTools`), the risk lookup
(`getRisk`), the dispatch (`executeTool`) and the Tools screen alike: a tool on
the device — built-in or discovered AppFunction — always owns its name, and
otherwise the first server in the user's order that publishes the name with it
switched on serves it. Any other server's entry is left out of the catalogue,
so the description the model chose from, the decision that gated the call and
the server that runs it are always the same one. There is no failover: a call
that fails on the serving server is not retried elsewhere, because the retry
would run under a decision made for another server and could repeat a side
effect of a call that timed out but is still running. The rule is applied twice
per call — once for the risk, once for the dispatch — and the pool may reconnect
a server in between, so the gate passes the risk it decided on
(`ToolExecutionContext.gatedRisk`) and the dispatch refuses the call when the
serving server's risk no longer matches.

**Bounded input.** `KoogMcpClient` is where a server's catalogue and results
enter the app, and the one place that covers both the agent and the Tools
screen, so the limits live there: a tool name outside the MCP naming rule is
not published (and cannot be called), descriptions are clamped, a catalogue is
capped by tool count and rendered size, and a result — or the message of an
error the call raises instead — is cut at the user's *Largest tool response*
budget, shared with `http_request`, with a marker.

**Deadlines.** Every round trip carries an explicit deadline applied in our
own code: **60 s** for a tool call, **30 s** for the connect handshake, both
via `withTimeoutOrNull` in `KoogMcpClient`. Two constraints shape that. The
deadline has to sit *below* the transport's own or it is decorative — the
default OkHttp read timeout resolved through Koog ended every MCP call at
exactly 10 s before this was set, so the socket floor is deliberately pinned
above the call deadline rather than left to the engine. And it must be
`withTimeoutOrNull`, never `withTimeout`: a timeout surfacing as
`CancellationException` propagates past the tool-error mapping and takes the
whole run down instead of failing one call. Ktor's `HttpTimeout` plugin is not
an alternative here — it does not apply to MCP's SSE-framed response path, so
installing it removes the engine's own socket timeout without supplying a
replacement. It is installed for two other limits: that socket floor, and the
**10 s** for opening the connection. The latter has to end well before the
handshake deadline, which starts first: with the two equal, an address nothing
answered at was reported as a server that accepted the connection and went quiet.

**Local network access.** From Android 17 on, the system silently drops an app's
connections to the local network until the user grants `ACCESS_LOCAL_NETWORK`.
`LocalNetworkAccess` (domain; `AndroidLocalNetworkAccess` in `data/network`) says
whether an address needs that permission and lacks it — by the addresses its host
resolves to, so a public name pointing at a machine at home counts. It is asked
in two places. A settings screen asks it before an action the user started
(`LocalNetworkPrompt`) and shows the system's question. A client asks it after a
connection did not open, to name the cause: `localNetworkDiagnosis`, a Ktor
plugin in the MCP client and in every model client, and `explain` in
`http_request`. No request is held back beforehand: traffic through a VPN is not
guarded, and an address cannot tell whether it goes through one.

The call deadline is backed by a second, independent limit one level up:
`TaskQueueManagerImpl` is a single serial worker, so an unbounded call does not
merely stall its own run — it freezes every chat behind it. Its **silence
valve** (`SILENCE_TIMEOUT_MS`, 5 min) fails a task that has emitted nothing
for that long, with the typed reason `RUN_STALLED`. It measures **silence, not duration**, because a healthy
generation streams per token and must never be cut for being long; and it
exempts the wait after `WaitingForApproval` / `AwaitingClarification`, where
silence is the expected state, re-arming at the next emission. Two limits
rather than one deadline: the transport limit bounds a known call, the valve
bounds anything that stops making progress for a reason nobody anticipated.

**Capability negotiation.** The client advertises no MCP client capabilities
(`roots` / `sampling` / `elicitation`), and a spec-abiding server does not
publish tools that depend on them — against the reference server the app sees
13 of 16 tools while the status row reads `ok`. The server behaviour is
correct; the silence on our side is not, so `docs/user-guide.md` carries an
explicit note. A missing connection and a missing tool are reported as
*different* failures on purpose (`IllegalStateException` vs
`IllegalArgumentException`): telling the agent a torn-down connection means
"tool not found" makes it plan around a capability it actually has.

### 4.3.1. Cleartext (unencrypted HTTP) policy

Android's `network_security_config.xml` supports neither ranges nor wildcards,
so "permit HTTP to any private-LAN address" — the scenario a local Ollama or
MCP server *is* — cannot be expressed there. The manifest therefore permits
cleartext, and the rule lives in `domain/services/CleartextPolicy.kt`:
unencrypted traffic is allowed only to a loopback or private address the user
has explicitly approved, and never to a public host (which cannot be approved
by construction). Private means an RFC-1918 IPv4 literal or one of the IPv6
literals `::1`, `fc00::/7` (unique local) and `200::/7` (the Yggdrasil overlay,
which encrypts its own traffic).

Consent is taken where the address is typed — the Ollama base URL and the MCP
server URL — not at request time: the network layer is three unrelated stacks
and none of them can ask a person a question. Approved origins are stored as
canonical `scheme://host[:port]`, so a different port is a different decision.

Enforcement points, one per stack:

| Stack | Gate |
|---|---|
| Koog/Ktor — a server the user runs: Ollama, an OpenAI-compatible server (chat and embeddings) | `ModelNetworkGate.endpointRefusal()`, asked by `KoogClientFactory` and `OllamaEmbeddingProvider`; then `KoogTransportFactory` on every hop of every model client |
| Ktor — MCP | `McpConnectionPool` (the only place a connection is opened) |
| Shared OkHttp | `CleartextGuardInterceptor`, on every request |

The Koog row used to name `KoogClientFactory.rawOllama()` alone, and the Ollama
embedding client — a second Koog client built from the same address — skipped the
rule entirely. Both now ask one gate, which also applies the local-only restriction
(§4.4).

The host is read by `CleartextPolicy.hostOf`, a small parser of its own, while the
connection is opened by Ktor's. Where they could disagree the policy refuses
instead of guessing: an authority containing `\` or whitespace has no host (Ktor
reads `https://evil.example\@192.168.1.42` as `evil.example`), and an IPv4 octet
with a leading zero is not private (`inet_aton` reads `010` as octal). An IPv6
address is read by `Ipv6Literal`, strictly: a bracketed host followed by anything
but a port has no host (Ktor reads `http://[fd00::1].evil.example` as a name), and
a zone id or an IPv4 tail inside the brackets is not an address.
`LocalOnlyPolicyParserAgreementTest` checks adversarial URLs against Ktor itself.

The interceptor runs per request rather than per connection, so it also catches
a redirect trying to downgrade `https` to `http`. The Koog / Ktor model clients,
which the platform used to cover app-wide and the move left open, are covered by
`KoogTransportFactory`: a Ktor send hook that sits inside Ktor's redirect
handling and applies `ModelHopRule` — the cleartext rule, and the local-only
restriction while it is on — to every hop before it is sent.

The pair of checks is one function, `domain/connection/EndpointRule`, read by the
gate before a client is built, by `ModelHopRule` on every hop, and by the settings
forms while an address is typed — so a form cannot accept an address the
send-time check then refuses.

### 4.4. Cloud LLM providers

Cloud providers (`openai`, `anthropic`, `google`, `deepseek`, `openrouter`,
`groq`, `ollama`, `openai_compatible`) implement the `CloudLlmProvider` interface
in `domain`. OpenRouter, Groq and a server the user runs are Koog's own OpenAI
client with other settings (`data/engine/OpenAiCompatibleClients`): OpenRouter and
Groq at fixed addresses, the user's server at the address they enter (with `/v1`,
paths relative to it), and without an `Authorization` header when it has no key.
None of the three has a default model; the factory refuses a client until one is
chosen (`CloudClientUnavailability.MissingModel`). They are
dispatched by the single unified `CLOUD` node, which takes the
provider id as a parameter — there is no provider-specific node type,
and adding a new provider does not require touching the pipeline
engine. API keys live in the Keystore-backed encrypted store (see §5.2)
and are never serialized into DataStore or git.

**Local-only restriction.** *Block network from local model* is enforced by
`data/engine/ModelNetworkGate`, the one decision every client carrying model
traffic asks before it is built: the chat clients in `KoogClientFactory` (Cloud
nodes, structured output, `delegate_task`) and both network embedding providers
(memory search and writes). While the restriction is on, hosted providers are
refused and a server the user runs (Ollama, an OpenAI-compatible server) is
admitted only when its host is `localhost`, a loopback / RFC-1918 IPv4 literal or
a private IPv6 literal (`domain/services/LocalOnlyPolicy`) — **whatever the
scheme**, because `CleartextPolicy` answers whether traffic may be unencrypted
and waves every `https://` address through. Host names are refused: a name says
nothing about where DNS will send the request. A refused embedding provider
reports itself unavailable, so `EmbeddingProviderResolver` falls back to the
on-device model. Most tools are outside the restriction — MCP servers and
`http_request` have their own controls — with one exception: the built-in
`search_tool` asks `ModelNetworkGate.networkToolRefusal` before it opens its
connection, and `ToolRepositoryImpl` withholds it from the agent-facing
catalogue while the restriction is on. It is inside because it has neither of
the controls the other two have: no allowlist, no per-call confirmation
(`READ_ONLY`, and a built-in's risk cannot be overridden), and it is on from
first launch. The check sits in `SearchTool` rather than the repository because
`SearchAppFunction` reaches the same method without passing through it.

The factory reports *why* a client is `null` through
`CloudLlmClientFactory.unavailabilityOf` (a `CloudClientUnavailability`), decided
by the same checks in the same order. Callers used to re-derive the cause, and
blamed the restriction — or a missing API key — for an address the cleartext rule
had refused.

**Connection checks.** *Test connection* on a provider screen and in the MCP
server form runs one check against the values in the form
(`domain/connection/ProviderConnectionChecker`, `McpConnectionChecker`). A
provider check asks for the model list once, on the transport and deadlines a
run uses — no retry policy, no prompt (OpenRouter's key is checked first, because
its model list answers any key). OpenAI, Anthropic, Google and DeepSeek are asked
by the client `KoogClientFactory` builds; Ollama, and the providers reached
through the OpenAI API, by a request the check sends itself, reading only the
model names — Koog's own decoder refuses an OpenAI-API list without `created`,
as LM Studio sends it. An MCP check connects a throwaway `KoogMcpClient`, lists
the tools and disconnects, outside `McpConnectionPool`. What stops a check before it sends is
`ConnectionPreconditions`, which the form also reads to disable the button with a
reason; a failed check is named by `data/network/ConnectionFailureClassifier`
(rejected key, wrong path, rate limit, server error, unknown host, refused port,
connect or read deadline, not an MCP endpoint, refused redirect).

**Transient-failure retry.** Every cloud `LLMClient` built by
`KoogClientFactory` or `DefaultKoogEmbedderFactory` — chat completions and the
cloud / Ollama embedding clients alike — is wrapped with an exponential-backoff
retry policy before use (`data/engine/retry/CloudRetryWrapper` building a
`RetryingCloudLlmClient`, which replaced Koog's `RetryingLLMClient`). The decision
is `CloudRetryPolicy`'s: a failure carrying an HTTP status is judged by that
status alone (429 / 500 / 502 / 503 / 504 / 529 retried, anything else not — Koog
searched the message text, body included, for the number); a failure with no
status keeps Koog's text rules unchanged, so a socket timeout is still not
retried. The wait is the one the provider asked for — the `Retry-After` header,
which `KoogTransportFactory` records on the transport because
Koog's exceptions carry no headers, or a wait named in the error text (Groq's
`1m2.5s` included) — or else exponential backoff with jitter. A requested wait
over the 30 s ceiling fails the call with `RetryAfterExceededException` instead
of being slept through. Coroutine cancellation is always honoured (re-thrown,
never swallowed), and a streamed answer is retried only before its first frame.
The attempt budget (`cloudRetryMaxAttempts`, 1–5, default 3; `1` returns the raw
client unwrapped, disabling retries) and the base delay (`cloudRetryBaseDelayMs`,
100–10000 ms, default 1000) are configurable under Settings → Providers. Each
retry is reported just before it is sent; a retried `CLOUD` node surfaces it on
the console as a muted `RUNTIME` warning (`Cloud retry 1/2 for openai`).

**Deadlines.** Every Koog model client — the chat clients `KoogClientFactory`
builds and the embedding clients `DefaultKoogEmbedderFactory` builds — carries one
shared `ConnectionTimeoutConfig`, `CloudClientTimeouts.CONFIG`: **60 s socket**,
**30 s connect**, **900 s request**. `KoogClientTimeoutKonsistTest` refuses a
construction that does not pass it; the embedding clients were once built without.
The socket value is the load-bearing one, because Ktor applies it *per read* —
it bounds how long a provider may stay **silent**, not how long a healthy
answer may take, the same rule the task queue's silence valve uses. An
embedding request is not streamed, so there the socket value bounds the wait
for the whole answer (a batch is at most 64 texts). Passing
no config is not a neutral choice: Koog's own default is 900 s for both request
and socket, measured at 900 033 ms against a stalled provider. Unlike the MCP
SSE path above, `HttpTimeout` *does* apply here.

**A dropped stream is a failure, not an answer.** On the OpenAI-compatible
clients a socket cut mid-answer ends the flow **normally**, with no exception,
and the frames are byte-identical to a healthy stream apart from
`End.finishReason` being `null` instead of `"stop"`. Every caller that turns a
cloud stream into an answer therefore rejects a stream that ended without a
finish reason rather than forwarding half an answer: `CloudLlmNodeExecutor`
(`NodeExecutionResult(error = …)`), the cloud client of the structured-output
gate (`CloudAnswerRejectedException`, which the node's error path shows as a
provider failure) and `delegate_task` (an `Error:` result). All three ask one
rule, `domain/engine/CloudStreamEnd`, and `CloudStreamEndCallersGuardTest` keeps
a new reader of `executeStreaming` from skipping it. The check is enabled **per
provider and only where measured** (`CloudStreamEnd.reportsFinishReason`),
because the inverse mistake fails working
runs: Koog's Ollama client never emits a finish reason at all, so it is excluded
and a mid-answer cut there still reads as a short but complete reply. Anthropic's
and Google's clients raise `IncompleteStreamException` on a cut instead, which
all three callers report in the same words (`CloudStreamEnd.isCutOff`). On
OpenAI the check also depends on the model: Koog streams a model that supports
only the Responses API (the Codex and Pro lines) through that API, where a
complete answer ends without a finish reason and a cut one fails inside Koog
(`requireEndFrame`), so the check applies to Chat Completions models only.
`OpenAiResponsesStreamEndToEndTest` runs every OpenAI model the app offers
through Koog's real client against a local server, so a model routed differently
from that assumption fails the build.

**A finish reason is read, not only looked for.** A provider that stops an
answer at a length limit, declines it or breaks it off also ends the stream
normally, with a reason that says so. `CloudStreamEnd.of` turns the reason into a
`CloudAnswerEnd`: whole, stopped at a length limit, refused, interrupted, cut
off, or a reason the app does not know. Refused, interrupted and cut-off answers
are failures for every caller. A length limit depends on who asked. A Cloud node
delivers the text, writes a console line and has `LengthLimitNotice` put a
`SYSTEM` row into the chat, once per provider and run tree; the row is written
when the answer arrives, because a run resumed after a pause replays the node's
text and no longer knows how that answer ended. `delegate_task` returns the text
as `Partial:`. The structured-output gate needs a whole answer and fails, as does
a Cloud node whose limit was reached before any text. Two gaps remain in Koog:
its Ollama client drops `done_reason`, and its Responses client drops the event
of an answer stopped at the limit, which therefore reads as cut off.
`CloudAnswerEndEndToEndTest` runs the three callers against a local server with
the reasons each provider documents.

**Error text is scrubbed before it is shown.** Google authenticates by query
parameter, so an ordinary socket timeout arrives carrying the API key in the
quoted URL. `CloudErrorSanitizer` (pure `domain`) masks secret-bearing query
parameters and `Bearer` fragments, and substitutes the exception type for a
message that trails off into the literal word `null`. It is applied in three
layers: each executor that calls a provider scrubs its own error; the engine
redacts every node error, forwarded `Error` state and console line at the one
point they all pass (so the run record, the exports, the console and the trace
are covered even for an executor that forgets); and `CrashlyticsTimberTree`
sends no error text at all — each link of a cause chain keeps only its type and
stack frames, a message only its call-site template, never the values
formatted into it — and still redacts the template as a backstop.

**Cloud-backed structured output.** A structured node (§3.5) can run its
validate-and-repair gate against a cloud provider instead of the on-device
model. The node carries the choice in its `cloudProvider` field, exposed as
an **Engine** selector (On-device by default) in both the in-app and browser
pipeline editors. The data-layer `KoogStructuredInferenceClientFactory`
backs the `CloudStructuredInferenceClientFactory` seam. The request carries
no response schema and switches no JSON mode on — the gate asks for a JSON
object, a top-level JSON array or a bare token, and no one schema fits all
three — so a cloud answer can be prose like a local one, and the gate keeps
its configured repair budget on either engine. If a cloud
provider is selected but unavailable, the node notes it on the console and
falls back to the on-device model. The gate remains the single source of
structural validation regardless of which engine produced the output.

### 4.5. File and HTTP tools (the workspace contour)

The agent has a private **workspace** — a single jailed directory
(`files/agent_workspace/`) behind the domain interface `AgentWorkspace`
(impl: `data/local/AgentWorkspaceImpl`) — plus an outbound `http_request`
tool. These are ordinary `LocalToolExecutor`s, so they flow through the same
`ToolRisk` → HITL machinery as every other tool (§4.2); what makes them a
distinct *contour* is that, in combination, they form a read-then-exfiltrate
path that the design deliberately constrains. The honest at-rest and
threat-model framing lives in [`SECURITY.md`](../SECURITY.md); this section
is the structural map.

The seven file tools and their effective risk:

| Tool         | `ToolRisk`     | Touches                                              |
|--------------|----------------|-----------------------------------------------------|
| `read_file`  | `READ_ONLY`    | reads one text file (token-budget truncated)        |
| `list_files` | `READ_ONLY`    | path-sorted listing with size / mtime               |
| `find_files` | `READ_ONLY`    | glob search over relative paths                     |
| `write_file` | `SENSITIVE`    | atomic create / overwrite, quota-checked            |
| `edit_file`  | `SENSITIVE`    | unique-anchor find-replace in an existing file      |
| `append_file`| `SENSITIVE`    | adds to the end of a file, creating it if missing   |
| `delete_file`| `DESTRUCTIVE`  | irreversible single-file delete                     |
| `http_request` | `SENSITIVE` (GET) / `DESTRUCTIVE` (POST/PUT/DELETE) | outbound HTTP(S) to an allowlisted host |

Two integrity boundaries sit underneath the risk gate:

- **The canonicalisation gate.** Every relative path a file tool supplies is
  resolved through `AgentWorkspace.resolve` — the single canonicalisation
  point every other method funnels through — and checked for containment. A
  `../` traversal, an absolute path, or a symlink that escapes the directory
  is refused with a typed `WorkspaceError.PathOutsideWorkspace` before any I/O
  — a tool can only ever act inside the workspace. A path the filesystem cannot
  take, or a new name with control characters or over the length limits, is
  `WorkspaceError.InvalidPath` (rules: `WorkspaceNamePolicy`). Size and entry
  quotas (`WorkspaceError.TooLarge` / `QuotaExceeded`) are enforced in the same
  layer, over one walk that never follows a symbolic link.
- **The HTTP allowlist gate.** `http_request` is published to the agent only
  when the user's allowed-domains allowlist is non-empty (Settings → Tools →
  Allowed domains, persisted in DataStore under `allowed_http_domains`). The
  per-call risk, the exact-host check, redirect re-validation, and the
  stored-credential filter all live in the pure `HttpRequestPolicy`, which
  both `ToolRepository.getRisk(name, arguments)` and the executor's own
  enforcement read from, so the gate and the actual refusal cannot diverge.

```mermaid
flowchart LR
    Untrusted["Untrusted input<br/>(imported file · tool result)"] --> Read[read_file<br/>READ_ONLY]
    Read --> Model[Model in a pipeline node]
    Model -->|proposes a call| Risk{ToolRepository<br/>.getRisk}
    Risk -->|READ_ONLY| Run[Execute]
    Risk -->|SENSITIVE / DESTRUCTIVE| HITL[HITL gate<br/>Approve / Deny]
    HITL -->|approved| Policy{http_request?}
    Policy -->|yes| Allow[HttpRequestPolicy<br/>allowlist · https · no stored key · redirect re-check]
    Policy -->|no| WS[AgentWorkspace<br/>canonicalResolve · quota]
    Allow -->|host allowed| Run
    Allow -->|refused| Obs[ToolResult.Error<br/>→ observation log, run continues]
    WS -->|inside sandbox| Run
    WS -->|escapes / over quota| Obs
```

A refused tool call (path escape, quota exceeded, non-allowlisted host,
stored-key leak) never crashes the run: it maps to a `ToolResult.Error` that
lands in the observation log, and the pipeline keeps executing.

### 4.6. Crash reporting and distribution flavours

Crash reporting sits behind the domain port `CrashReportingRepository`
(`setEnabled` / `recordException` / `setCustomKey`), so the rest of the app —
`App`, `GraphExecutionEngine`, the Settings privacy delegate, the
`CrashlyticsTimberTree` log sink — depends only on the flavour-agnostic
interface and never imports the Firebase SDK.

The app declares a `distribution` product-flavour dimension with two flavours,
and the crash-reporting implementation is the **only** behavioural difference
between them:

| Flavour | `CrashReportingRepository` impl | Firebase on classpath | Channel  |
|---------|---------------------------------|-----------------------|----------|
| `full`  | `FirebaseCrashReportingRepositoryImpl` (`src/full`) | yes (`fullImplementation`) | Play / direct APK |
| `foss`  | `NoOpCrashReportingRepository` (`src/foss`) — records nothing | **none** | F-Droid |

Each flavour source set ships its own `di/CrashReportingModule` (same FQN,
exactly one compiled per build) that binds the interface to the flavour's impl;
the `full` module also provides the `FirebaseCrashlytics`
singletons. The shared `main` graph contains no Firebase binding at all — a
Konsist guard (`FirebaseIsolationKonsistTest`) fails the build if any `main`
source imports `com.google.firebase.*`. The `foss` build additionally hides the
in-app crash-reporting consent toggle via `BuildConfig.CRASH_REPORTING_AVAILABLE`.
Build-time mechanics (conditional Google plugins, F-Droid build) live in
[`release.md`](release.md) § *FOSS / F-Droid build*.

---

## 5. Persistence

### 5.1. Room

The local database (`AppDatabase`, `agent_database.db`) holds chat
sessions and messages, long-term memory chunks, local-model metadata,
pipelines (nodes and connections), prompt templates, pipeline-run
lifecycle records and the per-run execution trace. DAOs are split per
aggregate (`ChatDao`, `MemoryDao`, `PipelineDao`, …) and live under
`data/local/dao/`.

**Archiving is a flag, not a deletion.** Putting a chat away writes
`chat_sessions.isArchived` plus the instant `chat_sessions.archivedAt` in a
single statement, so the flag and the instant cannot drift apart, and removes
nothing: messages, runs, trace steps and the history-compression summary all
stay, which is what makes restoring lossless.
The thread list and the archive surface are two queries over the same table
(`getSessionsFlow(includeArchived = false)` / `getArchivedSessionsFlow()`), and
the archive orders by `archivedAt` rather than `updatedAt` so that a background
run writing into an archived chat cannot reshuffle it (the ordering coalesces to
`updatedAt`, which keeps a row archived before the column existed in a sensible
position instead of sinking it). See
[Archiving chats](user-guide.md#archiving-chats) for the user-facing behaviour.

**Run trace (buffered write-through).** While the execution engine
walks a graph it appends every console event and every node's
input/output snapshot to the persistent run trace through the domain
interface `RunTraceRepository`. The Room-backed implementation
(`RunTraceRepositoryImpl`) never commits per event: records accumulate
in an in-memory buffer and reach `trace_steps` as a single batch insert
when the buffer fills (32 records) or a short timer elapses (500 ms),
so trace persistence does not compete with on-device inference for
disk I/O during token streaming. The engine force-flushes the buffer
at every suspension point (tool-approval and clarification waits) and
at the terminal point of the run — including cancellation — so the
persisted trace is complete whenever the run can pause, end, or the
process can be killed. Records carry a per-run monotonic sequence
number; the chat console replays the stored trace of a session's
active (or latest) run on open and merges live events on top by that
sequence, which keeps the replay/live seam free of duplicates. Trace
rows cascade-delete with their parent `pipeline_runs` row. A queue item
that failed while its queue carried on (`stopOnError` off) gets a node
record too: an empty output and the redacted error in
`trace_steps.failure` (v73), so a resume replays the failure. The
console's Vars and Traces tabs leave that record out, as they leave the
visit out while the run is live; its error is already a console line.

The model calls of a run live in their own table, `model_calls`, in the same
`seq` numbering: an on-device call with its full prompt and output, the
sampling and seed, the model file and its registry checksum, the backend and the
context window; a cloud call with its provider and model only. They go through
the same buffer and reach storage in the same transaction as the trace rows
flushed with them (`TraceStepDao.insertBatch`), and the read merges both tables
back into one ordered trace. The run header (seed, sampler, versions, device)
sits on the root run's `pipeline_runs` row. The model file's checksum is
computed once per file — by the download's check for a file the app downloads,
in the background for any other — and kept in `local_models` with the file's
size and modification time; a file that changed since reads as not hashed.
`local_models.sourceSha256` (v72) keeps the hash the source published when a
download matched it; a model is shown as verified only while the file's current
hash still equals it.

Migration rules:

- Schema migrations are explicit
  (`Migration(oldVersion, newVersion) { … }`), one file per step under
  `data/local/migrations/` (`Migration<old>To<new>.kt`), and registered
  through one ordered list, `ALL_MIGRATIONS`, which `AppModule` passes to
  `addMigrations(...)`. There is **no destructive fallback on upgrade**, so an
  in-place version bump preserves user data; a missing migration fails fast in
  development instead of silently dropping tables. Destructive recreation is
  retained only on **downgrade** (`fallbackToDestructiveMigrationOnDowngrade`),
  which forward migrations cannot handle. A JVM test fails when the list has a
  gap or does not end at the schema version the build exports; another runs
  every step from the oldest exported schema (v23) on real SQLite and validates
  the schema it leaves against the exported one, in the build gate; an
  emulator `MigrationTestHelper` suite checks data preservation step by step
  and runs the whole list from the oldest exported schema to the newest.
- Auto-migrations are allowed for additive changes only.
- DAO methods returning `Flow<T>` are annotated with `@Query` — no
  ad-hoc reactive wrapping.
- Operations that touch multiple tables use `@Transaction`.
- `CoroutineDispatcher` is injected into data sources for
  testability; heavy I/O runs on `Dispatchers.IO`.

### 5.2. At-rest encryption

The Room database is encrypted at rest with **SQLCipher** via
`SupportOpenHelperFactory` from `net.zetetic:sqlcipher-android`.
Encryption applies to every table that may hold user-derived content:

- `chat_messages`, `chat_sessions` — user messages and LLM replies.
- `memory_chunks` — long-term memory fragments distilled from
  conversations; `memory_chunk_history` — the earlier texts of chunks a
  newer statement replaced.
- `trace_steps` — the persistent pipeline-run trace: per-node
  input/output snapshots and console log events, all derived from
  user input.
- `pipeline_runs` — run lifecycle records (status, current node,
  graph content hash, error message, the original user prompt).
- `pending_interactions` — parked background HITL requests: the staged
  tool name and arguments awaiting approval, or the clarification
  question awaiting an answer.

Secrets — the SQLCipher passphrase, per-provider cloud API keys, the
HuggingFace access token, and MCP credentials and custom headers —
live in **`KeystoreBackedPrefsStore`** instances (`data/local/crypto/`):
plain `SharedPreferences` files whose values are encrypted with
**AES-256-GCM under a dedicated, non-exportable Android Keystore key**
(`AndroidKeystoreAeadCipher` behind the `AeadCipher` boundary, framing
in `AesGcmCodec`). Each value is authenticated with associated data
derived from the store name and the entry key, so a ciphertext copied
between slots fails authentication instead of decrypting under the
wrong label. This replaced the deprecated `EncryptedSharedPreferences`
(and removed the `androidx.security:security-crypto` dependency): with
the data key living directly in the Keystore there is no intermediate
wrapped-keyset file left to corrupt, and opening a store can no longer
fail — failures move to individual value reads, where each consumer
applies its own recovery policy. The replacement shipped without a data
migration under the pre-release storage policy: pre-existing installs
go through the startup recovery screen (explicit wipe) and re-enter
their API keys.

The passphrase lifecycle is asymmetric by design
(`EncryptedDbPassphraseProvider`):

- A passphrase is **generated only while no database file exists yet**.
  Once a database is present it is never regenerated: any failure to read
  the stored value (missing or malformed entry, failed authenticated
  decryption) or a key/file mismatch detected at open time raises a typed
  `DbPassphraseUnavailableException` that routes to the startup recovery
  screen, where the user chooses between retrying and an explicitly
  confirmed wipe. Silent self-healing of the passphrase store is allowed
  only while no database exists, because then nothing can be orphaned.
- The passphrase is resolved **lazily at the first real database open**
  (`DeferredPassphraseOpenHelperFactory`), not during dependency injection,
  so a keystore failure surfaces where the UI can handle it; best-effort
  background maintenance skips its work instead of crashing while the
  recovery screen is up. The upkeep a cold start arms from `MainActivity`
  runs through `StartupMaintenance`, one isolated step at a time: it reads
  the database while the splash is still finding out whether it opens, and
  an uncaught throw there once killed the process before the recovery
  screen could appear.
- The API-key store (and the Hugging Face token) applies the opposite,
  availability-first policy: a value that can never be decrypted again
  is dropped and reported as unset — keys are user re-enterable, so
  availability wins there. `KeystoreBackedPrefsStore` marks each read
  failure lasting or passing (`SecretReadFailure`): lasting only when the
  tag does not verify, the key is gone, corrupted or invalidated, or the
  framing is broken. A passing failure drops nothing; the value reads as unset and
  is read again on its next use.
- The confirmed wipe (`ResetLockedDatabaseUseCase`) deletes the database
  and its passphrase through `DatabaseResetService`, then — only if that
  succeeded — asks `AgentWorkspace`, `AttachmentStore` and
  `TransientCacheSweeper` to erase their content, and `BackupRestorer` to
  erase a restore staged from a backup (it holds copies of those files). Settings and the other
  secret stores are kept, and so are downloaded model files: the next
  start's `RediscoverDownloadedModelsUseCase` (a stage of
  `AppInitializationUseCase`) registers every model file in the downloads
  directory that no registry row names. The start never loads the model
  itself — the first run that needs it does, through `LoadModelUseCase`.

None of these stores enters Android backup or device transfer
([SECURITY.md § Backup and device transfer](../SECURITY.md#backup-and-device-transfer)).
`PersistentStorageInventoryGuardTest` inventories every storage root the
code uses, with three decisions — Android backup, the wipe, and the app's own
encrypted backup archive — and checks the backup rules, the wipe and the
archive's entries against it.

Inside the encrypted database, `memory_chunks.embedding` is stored as a
**BLOB of little-endian IEEE-754 float32 values** (4 bytes per
component). `EmbeddingBlobCodec` converts between the binary column and
the in-memory `FloatArray` at the storage boundary; the memory
export/import JSON format is unaffected and keeps embeddings as plain
number arrays.

User-tunable settings (sampling parameters, timeouts, pipeline-step
bounds, default pipeline id, opt-in flags) live in **DataStore**, one
instance per feature module. DataStore is not encrypted — it is
explicitly reserved for non-sensitive preferences. Any value that is
sensitive (an API key, a passphrase, a personal identifier) goes
through a `KeystoreBackedPrefsStore` instead.
A stored setting is found again by its key name and value type alone, so
renaming either loses what the user set. `PreferenceStorageSnapshotTest`
pins every key and the names of the settings files against the sources.

Code reads settings through **sections** in `domain/repositories/`:
`GenerationSettings`, `NetworkSettings`, `MemorySettings`, `ToolSettings`,
`RunSettings`, `EntryPointSettings`, `PrivacySettings`, `AppStateSettings`,
and `SettingsReset` for the two resets that span several of them. A consumer
depends on the section it reads. `SettingsRepository` is the union of all
sections, kept while existing consumers move off it;
`SettingsCompositeConsumersTest` refuses a new production dependency on it.
Each section is implemented by a store in `data/local/settings/`
(`AppStateSettingsStore`, `ToolSettingsStore`, …) over the same DataStore; a
store owns its keys, their defaults and, for the Hugging Face token and MCP
credentials, their place in the encrypted secret store. `SettingsResetStore`
writes both resets, each as one atomic edit in which every store writes its own
part. `SettingsManager`, the composite, only delegates. Every section is bound
to one instance, which is a class-level `@Singleton`
(`SettingsSingletonScopeTest`): a scope on each binding alone would build one
instance per binding, each with its own in-memory credential cache.

#### Storage tiers at a glance

The app keeps data in four tiers, each with a different at-rest posture.
The split is deliberate: structured user-derived rows get the app's own
cipher; secrets get the Keystore; non-sensitive knobs and bulk files rely on
the OS sandbox plus file-based encryption (FBE). The asymmetry between the
SQLCipher-encrypted database and the FBE-only workspace is called out
explicitly in [`SECURITY.md`](../SECURITY.md) (*Agent file workspace*).

| Tier                          | What it holds                                                                                                  | At-rest protection                                                        |
|-------------------------------|---------------------------------------------------------------------------------------------------------------|---------------------------------------------------------------------------|
| **Room DB** (`agent_database.db`) | `chat_messages`, `chat_sessions`, `memory_chunks`, `memory_chunk_history`, `trace_steps`, `pipeline_runs`, `pending_interactions`, pipelines / presets / prompt templates | **SQLCipher** (full-database AES) under the app's Keystore-held passphrase |
| **Keystore-backed stores** (`KeystoreBackedPrefsStore`) | SQLCipher passphrase, cloud-provider API keys, HuggingFace access token                                        | **AES-256-GCM per value**, key non-exportable in the Android Keystore      |
| **DataStore** (Preferences)   | Non-sensitive settings: sampling params, timeouts, default pipeline id, opt-in flags, `allowed_http_domains`, `app_function_risk_overrides` | **FBE + app sandbox only** (plaintext within the sandbox; no app cipher)   |
| **Agent workspace** (`files/agent_workspace/`) | Agent-produced and user-imported files (reports, exports, inputs)                                              | **FBE + app sandbox only** — *not* SQLCipher-encrypted (see `SECURITY.md`) |
| **Attachment store** (`files/attachments/`) | Downscaled JPEG image attachments of chat messages                                                            | **FBE + app sandbox only** — *not* SQLCipher-encrypted (same posture as the workspace) |
| **Restore staging** (`files/restore/`) | A restore from the app's own backup, checked and unpacked, from the check until the next start applies it; then the report of what it left for the user | Database: **SQLCipher** under this phone's passphrase. Settings and files: **FBE + app sandbox only**. The archive's provider settings and secrets are not here: a Keystore-backed store of their own holds them, destroyed with its key once applied |

**Image attachments.** A user message can carry one image. A picked or shared
image is read from its content URI — only another app's `content://` provider,
never a `file://` path or the app's own `FileProvider` (`ForeignContentUri`) — and
a camera photo from its capture file in `cacheDir/images/` (`ImageCaptureStore`,
which deletes the full-resolution original on every way out). The bytes are
decoded, EXIF-rotated, downscaled **preserving aspect ratio** (longest side
≤ 1536 px — a client-side storage bound; the model does its own token-budget
resize at inference time) and re-encoded to JPEG into `files/attachments/` by
`AttachmentStore` (domain interface; impl `data/local/AttachmentStoreImpl`). Only
the derived file is kept. The store-relative path plus MIME and pixel dimensions are
persisted on `chat_messages` (nullable columns added in `MIGRATION_38_39`,
schema v39) and carried on the domain `ChatMessage` / `AgentTask` as
`MessageAttachment`. By contract the attachment rides the **user message** but
does **not** travel the pipeline graph — only text does; an image-only message
substitutes an internal default instruction (`DefaultPrompts`) as the prompt.
Files are deleted with their owning message/session (`ChatRepositoryImpl`), and
a daily `AttachmentOrphanCleanupWorker` (mirroring `RunRetentionWorker`) sweeps
files no message references — the same charging + idle maintenance window. The
sweep skips files younger than a 24 h grace window, so an attachment that is
already on disk but not yet sent (still in the composer) is never reclaimed.
The same worker then runs `TransientCacheSweeper` over every handoff directory
in the cache registered in `TransientCacheDirectory` (camera captures, workspace
share copies, journal exports, voice clips), removing entries older than an hour
— the backstop for a file its owner never got to clean up. Last,
`LiteRtModelCache` deletes what LiteRT-LM cached for models that are no longer on
disk.
`TransientCacheDirectoryGuardTest` refuses a cache directory that is not in the
registry.

**Audio clips (transient, not a storage tier).** Voice-input clips are *not*
persisted alongside attachments: `AudioCaptureStore` writes them to the app
**cache** (`cacheDir/audio/`, FBE + sandbox, OS-evictable) and they are deleted
the moment transcription succeeds (§3.10). They never reach the database and
never enter the pipeline graph, so they appear in no storage tier above — only
the resulting transcript text does, as an ordinary chat message.

#### The app's own encrypted backup

The one way these stores leave the device together is a backup the user makes:
Settings → Privacy → *Backup & restore* → *Back up*. The file's layout is in
[backup-format.md](backup-format.md); what it protects, in
[SECURITY.md § Backup and device transfer](../SECURITY.md#backup-and-device-transfer).

- **Presentation.** `BackupViewModel` holds the password for the *Back up*
  route only, asks the screen to open the system *Create document* picker, and
  maps progress and the outcome onto the catalog's `BackupContent`.
- **Domain.** `BackUpToDocumentUseCase` owns the picked document. It opens it
  through `BackupDocuments`, runs `ExportBackupUseCase` (password of at least
  12 characters, secrets only when asked) and keeps the file only when the
  export completed: a failure, a cancellation or an unexpected error deletes it.
- **Data.** `BackupExporterImpl` derives the keys
  (`Argon2idBackupKeyDerivation`), lets `BackupContentCollector` gather the
  content — a database copy from `SqlCipherDatabaseSnapshotter` under a key made
  for this archive, the settings `PreferenceBackupPolicy` lets travel, the
  `BackedUpSecrets` owners' values when asked, the workspace and attachment
  files from `BackupFileSource` — and streams it through `BackupArchiveWriter`
  into AES-GCM chunks. `SafBackupDocuments` is the Storage Access Framework
  side: it keeps a persistable grant and records the document as unfinished in
  `AppStateSettings` from the moment it is opened until it is finished or
  deleted. So `StartupMaintenance` deletes a file a killed process left behind —
  but never the one a backup in this process is still writing, since the
  maintenance also runs when the activity is only recreated.
- **Restore.** `RestoreViewModel` drives *Restore from file…*.
  `InspectBackupDocumentUseCase` reads the picked file's open header, name and
  size — a file this build cannot read comes back as an answer, not a failure.
  `StageRestoreFromDocumentUseCase` hands the document and the password to
  `BackupRestorer.stage`, which authenticates and unpacks everything into
  `files/restore/` and readies the database there (`RestoreStager`,
  `StagedDatabasePreparer`); nothing the app uses changes.
  `SummarizeRestoreUseCase` weighs the staged manifest against this phone
  through `LocalDataCounter` (`BackupLocalDataCounter`) and the model registry.
  After the typed confirm, `BackupRestorer.commit` writes the commit marker and
  stops background work, and `RestoreViewModel` sets `AppRestartRequest`;
  `MainActivity`, not the screen, restarts the process with ProcessPhoenix, so
  leaving the screen while the commit finishes cannot lose the restart. The
  next start swaps the files in before Hilt exists
  (`PendingRestoreApplier` in `App.onCreate`, main process only), migrates the
  settings when DataStore first opens (`RestoredPreferencesMigration`), and
  `RestoreFinisher` — the first stage of `AppInitializationUseCase` — applies
  the secrets and the models' paths and writes the report.
  `AfterRestoreViewModel`, shown over the chat's destination, reads that
  report once: a sheet with what is left to do, whose downloads are the download worker's
  as on the Models screen, or the snackbar *Restored* through
  `TransientMessageRelay`.

### 5.3. JSON parsing

Pipeline import/export and tool-argument parsing use
`kotlinx.serialization` or `org.json.JSONObject` only — no manual
string parsing. `JSONException`s are caught and converted to typed
result classes (`PipelineImportOutcome`, `ToolResult.Error`).

---

## 6. Background work

The agent must survive backgrounding without being killed by the
system, and it must release native model memory when it is genuinely
idle. Three components coordinate that lifecycle:

| Component                  | Responsibility                                                                                |
|----------------------------|-----------------------------------------------------------------------------------------------|
| `AgentForegroundService`   | Keeps the process alive while a pipeline runs; shows a persistent notification.               |
| `AgentWorker` (WorkManager)| Executes deferred / scheduled tasks (driven by `ScheduleTaskUseCase`).                        |
| `AgentIdleManager`         | Watches device idle / Doze state and signals when the agent can safely unload the model.     |
| `AgentPowerManager`        | Watches charging and battery state; throttles or defers work on low battery.                  |
| `ScheduledTaskNotifier`    | Announces scheduled / trigger runs: the "Trigger fired" start notice and the "Task completed" / "Task failed" outcomes, each deep-linking into the session; and the "Trigger overdue" notice, deep-linking into the trigger (`knotwork://triggers/{id}`). |
| `TriggerWatchWorker`       | Periodic (~15 min) poll that evaluates due triggers through `FireTriggerUseCase` (the always-on path for time and network triggers, and the backstop for charging). |
| `ChargingTriggerSweepWorker` | Charging-constrained one-shot (`setRequiresCharging`) that the OS wakes the instant the device is plugged in, firing charging triggers without waiting for the poll. |
| `WorkManagerTriggerScheduler` | `TriggerScheduler` impl: registers / cancels the per-condition watches as triggers are created, edited, enabled or deleted, so changes take effect immediately. |
| `PendingInteractionMaintenanceWorker` | Periodic (6 h) expiry pass: fails runs whose parked approval / clarification outlived the approval window; then `NotifyStaleTriggersUseCase` announces each trigger that has gone overdue, once per silence. |
| `RunRetentionWorker`       | Daily (charging + idle) retention pass over `pipeline_runs` / `trace_steps` **and** the trigger-evaluation journal (age window + hard cap) — see *Run retention* below. |
| `MemoryCompactionWorker`   | Daily (charging + idle) long-term-memory compaction (see the memory lifecycle section).        |
| `ModelFileHashWorker`      | One-off SHA-256 pass over every installed model file without a current hash (a download's check records the hash it read, so a checked download leaves it nothing to read), scheduled when a model is registered and re-armed at start-up while a file is still unhashed (`ModelFileHashScheduler`; passes chain with `APPEND_OR_REPLACE`). The hash is kept with the model and its file stamp (size + modification time), so a run can name the exact file it used without reading gigabytes per run, and a file replaced on disk is hashed again. |
| `ModelDownloadWorker`      | Unique-per-file model download promoted to a `dataSync` foreground service, so a multi-gigabyte transfer survives leaving the screen or the app. Resumes a partial file over HTTP `Range` (`ResumableFileDownloader`), retries transport failures, and installs the finished file itself — the observing ViewModel may be long gone by then. `DownloadedModelInstaller` hashes the complete `.part` file, compares it with the SHA-256 Hugging Face published in its answer to the download (`X-Linked-Etag`, read only from Hugging Face's own hops), and only then renames and registers it; a mismatch deletes the file and fails the work with `CHECKSUM_MISMATCH`. A part already as long as the published file is checked again instead of downloaded again. Spends at most `DownloadForegroundBudget` (five hours of foreground time, one under Android's daily `dataSync` limit) and then pauses with a failure; starting the download again resets the budget and resumes. A pause or a checksum mismatch is recorded (`DownloadInterruptionStore`, a preferences file of its own) before the work fails, and announced by a notification (`ModelDownloadOutcomeNotifier`, family `MODEL_DOWNLOAD_OUTCOME`, keyed by file name); the Models screen (while no download runs), setup (on its Download step, while resumed, with no download followed and the picked model not installed — one per visit) and Discover (for its repository's files) show a record once and acknowledge it, and starting or cancelling the download drops it. |

A scheduled task is not a separate execution path: `AgentWorker`
enqueues the stored prompt through the same `TaskQueueManager` →
`GraphExecutionEngine` chain as an interactive message (with
`origin = SCHEDULER` on the persistent run record and normal — not
interactive — queue priority). Everything the engine persists for
interactive runs therefore lands identically for scheduled ones: the
user message, intermediate `isFinal = false` node messages, the final
answer, and the trace. The worker tracks completion through the
persistent `pipeline_runs` record (the in-memory state flow replays
stale terminal states and carries no run identity), promotes itself to
a foreground service via WorkManager's `setForeground()` for the
duration of inference (degrading gracefully when the OS forbids the
promotion from deep background), and — when the session the task was
bound to has been deleted — re-binds the run to a fresh auto-named
session. In a headless process (no activity, so no
`AgentForegroundService` and no `AgentIdleManager`) the worker unloads
the LLM engine itself once the run settles and no other session has an
active run.

The model-unload contract is non-negotiable: when the agent has been
inactive in the background for the configured idle window, the
foreground service triggers `LiteRtRepository.unloadModel()` to release
~hundreds of megabytes of native memory. The next user message
re-loads the model via `LoadModelUseCase`. This trade-off is
deliberate — a small cold-start cost is preferable to draining the
battery or starving other apps of RAM.

```mermaid
flowchart TD
    Start[User opens chat] --> Service[Start AgentForegroundService]
    Service --> Load[LoadModelUseCase<br/>→ LiteRtRepository.loadModel]
    Load --> Run[Pipeline runs]
    Run --> Idle{Idle window<br/>exceeded?}
    Idle -- no --> Run
    Idle -- yes --> Unload[LiteRtRepository.unloadModel]
    Unload --> Wait[Service stays alive,<br/>model evicted]
    Wait --> NewMsg{New message?}
    NewMsg -- yes --> Load
    NewMsg -- no --> Wait
```

### 6.1. Pipeline run lifecycle

Every execution — interactive or scheduled — is backed by a persistent
record in `pipeline_runs`, written through `PipelineRunRepository` at
each lifecycle point. The record is what survives process death: the
in-memory state flow dies with the process, the row does not.

```mermaid
stateDiagram-v2
    [*] --> QUEUED : enqueueTask
    QUEUED --> RUNNING : pipeline resolved,<br/>graph hash captured
    RUNNING --> WAITING_APPROVAL : HITL gate parked<br/>(live wait timed out)
    RUNNING --> WAITING_CLARIFICATION : clarification parked
    RUNNING --> COMPLETED : OUTPUT node reached
    RUNNING --> FAILED : node error
    RUNNING --> CANCELLED : user Stop
    RUNNING --> INTERRUPTED : process died<br/>(orphan sweep at next start)
    WAITING_APPROVAL --> QUEUED : decision recorded<br/>(checkpoint resume)
    WAITING_CLARIFICATION --> QUEUED : answer recorded<br/>(checkpoint resume)
    WAITING_APPROVAL --> FAILED : approval window expired
    WAITING_CLARIFICATION --> FAILED : approval window expired
    INTERRUPTED --> QUEUED : user taps Resume<br/>(within resume window)
    INTERRUPTED --> FAILED : user taps Discard
    COMPLETED --> [*]
    FAILED --> [*]
    CANCELLED --> [*]
```

Key invariants:

- **Terminal guard.** Every status write carries a SQL-level
  `status NOT IN (terminal)` guard, so a late writer can never flip a
  settled run back to an active state. The only sanctioned
  terminal-to-terminal transition is `INTERRUPTED → FAILED` (the user
  discarded the resume offer).
- **Orphan sweep.** On every cold start the app marks `INTERRUPTED`
  every non-terminal run that is not owned by the current process and
  not parked on a pending interaction — the in-memory machinery that
  could finish such a run died with its process.
- **Checkpoint resume.** A resumed run re-enters the queue as a
  resume-flagged task. The engine rebuilds a `ResumeContext` from the
  persisted trace and **replays** the recorded output of every node it
  already completed instead of re-executing it; the first node without
  a record continues live. Records are matched by node and visit, so
  each pass of a queue loop gets its own; a queue item that failed
  while its queue carried on replays as that failure. `INPUT` and
  `OUTPUT` are re-executed (they are trivial / terminal). A completed
  `TOOL` node replays its recorded observation without asking again —
  the tool is not called a second time; a `TOOL` node without a record
  (the one the run stopped at) re-resolves its call and passes the HITL
  gate again, where an answer given to its parked request applies only
  to the same call. The checkpoint is invalidated when the pipeline graph
  changed between interruption and resume (content-hash comparison) or
  when the run outlived the resume window; both only offer a full
  restart. A resume whose records no longer fit the walk (a node or
  visit other than the one the walk reached) ends at once and asks for
  a restart.
- **Nested run tree.** A `PIPELINE` node runs its callee as a
  first-class **child run** whose `pipeline_runs.parentRunId` points at
  the parent (a self-referential `ON DELETE CASCADE` foreign key, so
  retention of a root removes its whole sub-tree). The child run id is
  *deterministic* — `"<parentRunId>::<nodeId>::<visitIndex>"` — which is
  what lets resume continue the exact same child: the parent replays to
  its `PIPELINE` node (its `NodeIo` was never recorded because the node
  was in flight), recomputes the child id, and resumes the child run
  from its own trace rather than restarting it. The recorded graph hash
  is validated for every graph in the stack. Children are internal:
  session-level queries (reattach, status card, activity badge) filter
  to `parentRunId IS NULL`, and resume / park-settlement always act on
  the **root** of the tree (resolved by walking `parentRunId` up). A
  child's trace records carry a nesting `depth` so the console renders
  them indented under the spawning node. The autonomous-run ceilings are
  charged against a single `RunBudgetLedger` shared by the whole tree — it
  is part of `RunTreeContext`, which every node receives in
  `ExecutionScope.run` and a `PIPELINE` node hands whole to the sub-pipeline
  it starts (one level deeper) — so a sub-pipeline charges the
  parent's allowance and a breach at any depth fails the entire stack
  with a typed `RunTerminationReason`. The ledger is seeded from — and
  written back to — the root run record, so a ceiling keeps binding across
  a park and resume instead of restarting; work already replayed from the
  checkpoint is never charged twice.

  A second tree-shared guard rides the same `RunTreeContext` and
  answers a different question. The ledger bounds what a run **spends**;
  `GraphStuckDetector` (`domain/engine/stuck/`) bounds what it
  **repeats** — a sliding window over executed steps, observed at the
  same point the walk writes its `NodeIo` checkpoint, so the evidence
  behind a stop is exactly what the console can show. It recovers in two
  stages (a note injected into the next prompt-composing node's input —
  never into an `OUTPUT` node, which composes one but whose executor
  echoes its own input as the answer when a model returns nothing —
  then a forced stop reusing the shared `RunTerminationReason`). A
  replayed prefix rebuilds its window and carries forward whether the run
  had already been warned — otherwise a run that parks on every iteration
  would restart the escalation each time and never be stopped — but it
  never returns a verdict of its own, and the note it re-queues is what
  keeps the warning ahead of the stop. Which of the two speaks first depends on the signal: on a real
  cycle the detector's repetition signal reaches a verdict well inside the
  default step allowance, while a straight chain that merely repeats its
  answers has no repeated *node* to catch and is left to the ceilings —
  spending is what they measure. Neither can stop a run the other has
  already stopped: the walk leaves through one seam, which owns the single
  wording.

### 6.2. Two-phase HITL (background approvals)

The human-in-the-loop gate on `SENSITIVE` / `DESTRUCTIVE` tools waits
in two phases:

1. **Live phase** — the run suspends on an in-process deferred; the
   chat card or the approval notification completes it. This is the
   only phase an interactive, foregrounded session normally sees. The
   notifications of both phases build their actions through one helper
   in `ApprovalNotificationManager`: a `DESTRUCTIVE` call gets **Review
   in chat** instead of **Approve**, because the typed confirmation the
   card asks for cannot be collected from the shade.
2. **Persistent phase (park)** — when the live wait times out (the UI
   is gone, the user did not respond), the run **parks**: the staged
   tool name and arguments are written to `pending_interactions`, the
   run record settles into `WAITING_APPROVAL`, the engine flow ends
   without a terminal state, and the foreground service is free to
   stop. A high-importance notification stays actionable; approving or
   denying from it — even after process death — records the decision
   onto the parked record and resumes the run from its checkpoint, where
   the `TOOL` node consumes the decision under a TOCTOU guard (the
   re-resolved tool call must match the parked snapshot exactly, and an
   approval must meet the same risk it was given at; a denial applies at
   any risk). The decision is consumed before anything can end the gate
   early, and applied whatever the approval policy says at resume time:
   the policy only decides whether a *new* question is needed, so a denial
   recorded under a strict policy stays a denial after the user relaxes
   it. An answer the guard does not let through is not dropped into the
   policy either — the question is raised again, whatever the policy.
   Clarifications park the same way, answered via a deep link into the
   chat. An unanswered park is failed by the maintenance pass once the
   user-configurable **approval window** (default 24 h) elapses.

**An answer is addressed to a request, never to a session.** The gate
mints an identity (`requestId`) for every request it raises; the
`WaitingForApproval` state, the chat card, both notifications and the
parked record all carry it, and `SubmitApprovalDecisionUseCase` — the one
channel an answer reaches the gate through — settles the live gate only
when it waits on that identity, and otherwise only the parked record of
that identity (`recordApprovalDecision` writes only while the record
still parks it). The session cannot serve as the address: a park ends the
task and frees the serial queue worker, so a parked request and a live one
coexist in one session whenever a second run starts there, and "whatever
the session is waiting on" would let the answer given for one request
settle another. The same identity keys the notification: the live and the
persistent notification of one request share a slot, two requests get two,
and the gate removes a request's notification on every way its wait ends
except a park, whose ongoing notification takes over the slot.
`HitlDispatchKonsistTest` pins the seams this rests on — the call sites of
`executeTool`, `invokeByName` and `resumeWithApproval`, and who may hold a
built-in tool executor.

### 6.3. Run retention

`pipeline_runs` and `trace_steps` grow with every execution and hold
content derived from user input, so a daily `RunRetentionWorker`
(charging + idle + battery-not-low, alongside memory compaction)
applies `CleanupPipelineRunsUseCase`: terminal runs beyond the **last N
per session** window or older than the **max age** are deleted, their
traces cascading via the `trace_steps.runId` foreign key; legacy trace
rows that predate run attribution are aged out by the same cutoff.
Both limits are user-tunable in **Settings → Privacy** (defaults: 20
runs per chat, 30 days). Non-terminal runs — including parked
`WAITING_*` runs — are never retention candidates; their lifetime is
bounded by the approval window instead (see above).

The same worker runs `CleanupTriggerJournalUseCase` over the
trigger-evaluation journal (§6.4). Its bounds are domain constants rather
than settings — a 30-day window plus a 2000-row hard cap — because the
journal is diagnostic data the user never tunes, and the cap is what keeps a
misbehaving poll from growing the table without limit between age cutoffs.

### 6.4. Triggers and entry surfaces → background runs

A run no longer needs an interactive prompt to start. Two product
surfaces enqueue work into the same background path:

- **Automation triggers** fire a bound pipeline when a device condition
  is met — a time schedule (interval or daily), the device starting to
  charge, or gaining network / Wi-Fi connectivity. The decision is a
  pure-domain core: `EvaluateTriggerFiringUseCase` takes a `Trigger` plus
  a `PowerState` / `NetworkState` snapshot and the clock and returns
  *fire* / *re-arm* / *skip*, with no Android or I/O dependency.
  `FireTriggerUseCase` is the thin worker-side orchestrator around it:
  load the trigger, defer the yes/no to the evaluator, and on *fire*
  resolve the bound chat session, record the fire/disarm state, enqueue,
  and post the "Trigger fired" notification.
- **OS entry surfaces** — the **share target** and the **Quick Settings
  tile** — start a run from outside the app. Each is **inert until the
  user binds a pipeline** (the privacy default) and enqueues with an
  explicit `pipelineId` so it runs the user's choice regardless of the
  app default. The share activity is exported without a permission, so any
  installed app can start it directly: `LaunchSharePipelineUseCase` admits a
  share against `RunRateCeiling.SHARE` through `ShareAdmissionRepository`
  (count and record in one DataStore `edit`) before it stores or runs
  anything. A third surface, **external automation**, lets another app
  on the device ask for a run. Its binding is deliberately stricter than
  the other two — an **allowlist** rather than a default, so a request
  naming any other pipeline is refused rather than redirected. The request
  vocabulary, the status and refusal dictionaries, and the pure parser and
  authorizer that decide on them live in `domain`
  (`domain/constants/ExternalAutomationContract.kt`,
  `domain/models/ExternalAutomation*.kt`, `domain/usecases/automation/`),
  which keeps the whole admission decision testable off-device. Its consent
  switch and pipeline binding are rows of the Background settings category;
  its request journal is a screen of its own
  (`presentation/ui/automation/`), reading the same `domain` dictionaries so
  the user-facing sentences and the persisted discriminators cannot drift.
  Its callbacks leave through one seam, `ExternalAutomationCallbackSender`
  (the app's only `sendBroadcast`), which sends nothing while the contract
  is off and nothing over the contract's length ceilings.
  See [external-automation.md](external-automation.md).

Neither is a new execution path. A trigger, a tile tap and an admitted
external request land on `TaskScheduler.scheduleOneTime(...)` (the
`WorkManagerTaskScheduler` impl), which drives `AgentWorker` → the **same**
`TaskQueueManager` → `GraphExecutionEngine` chain as a `schedule_task`
run — only the `RunOrigin` differs (`TRIGGER` / `QUICK_TILE` /
`EXTERNAL`), recorded on the persistent `pipeline_runs` record for
accounting. A share (`SHARE`) enters the same `TaskQueueManager` directly,
as an interactive run, because the app opens into it. Everything in §6.1–§6.3
therefore applies unchanged: the persisted run lifecycle, foreground-service
promotion, headless engine unload, the two-phase HITL gate (a `SENSITIVE`
/ `DESTRUCTIVE` tool inside an **unattended** trigger run **parks** on a
persistent approval notification rather than auto-approving), and run
retention.

**Bound session.** A scheduled task inherits the chat it was scheduled
from; a trigger has no originating conversation, so it lazily owns one —
a session named after the trigger, minted on first fire and persisted
**only after** the enqueue succeeds (a failed fire strands nothing).
Recurring fires accumulate in that one session; a deleted session is
re-created on the next fire.

**Firing latency.** Every trigger gets its own periodic `TriggerWatchWorker`
registration, and the period depends on the condition: an interval trigger
uses its own interval (floored at the 15-minute platform minimum, with flex),
a daily trigger a 24-hour period with an initial delay to the next occurrence
of its time, and network / charging triggers the shared 15-minute poll.
Charging triggers additionally
register a charging-constrained one-shot (`ChargingTriggerSweepWorker`
via `setRequiresCharging`) that the OS wakes the instant the device is
plugged in — even with the app closed — so a charging trigger fires
within seconds instead of waiting for the poll; the poll remains a
backstop and the unplug edge re-arms the one-shot. Event triggers fire on
the *edge* into the satisfied state (an `armed` latch), so a sustained
state (e.g. an overnight charge) fires exactly once.

**Trigger-evaluation journal.** Background work that leaves no record is
undiagnosable, so every evaluation is persisted. The governing invariant is
**no silent skips**: each time a trigger is evaluated, *exactly one*
`TriggerEvaluation` row is written at the moment the decision is taken —
`Fired` / `ReArmed` / `Skipped(reason)` — tagged with the surface that woke
it (`POLL` / `EVENT` / `CHARGING_SWEEP`). The one wakeup that writes nothing
is a trigger deleted between the wakeup and its handling — there is no longer
anything to attribute a row to. The consequence is what makes the journal
useful: a trigger that did not run is either explained by a row, or has no
row at all, and that absence is itself evidence — the platform never woke the
app.

The record is completed in two phases, written at two seams:

1. `FireTriggerUseCase` writes the verdict through
   `RecordTriggerEvaluationUseCase`. On *fire* the row carries the
   **pre-minted `runId`** that is then handed to
   `TaskScheduler.scheduleOneTime(...)`, so the correlation exists before the
   run does. (The fire itself is made idempotent separately, by writing
   `markFired` and the disarm *before* the enqueue, so a retried wakeup cannot
   fire twice.)
2. `PipelineRunRepositoryImpl.finishRun` — the single choke point every run
   passes through on its way to a terminal state — attributes the outcome
   back onto that row by run id, gated on the transition actually happening
   and on `origin == TRIGGER`. `Success` / `Failure` / `CancelledBySystem`
   (the hosting process was killed) / `Cancelled` (the user stopped it) /
   `HitlTimeout` stay distinct, so a platform-reliability problem is never
   read as a pipeline failure.

The journal is a **pure observer**: `TriggerJournalRepositoryImpl` absorbs
storage failures on write and degrades to an empty result on read, so a
journal defect can never alter or abort the run it describes. The table
(`trigger_evaluations`) deliberately carries **no foreign key** on
`triggerId` — a diagnostic record must outlive the trigger it explains — and
its growth is bounded instead by retention (30-day window plus a hard row
cap) in `RunRetentionWorker`.

Two derived reads sit on top, both pure and both migration-free:
`TriggerHealthEvaluator` folds the latest evaluation and the latest fired
outcome per trigger (`observeHealthInputs`, two `MAX(evaluatedAt) GROUP BY
triggerId` queries) into `HEALTHY` / `STALE` / `ERRORED` — `null` for an
inactive trigger, no journal data at all reading `HEALTHY` (a freshly bound
trigger is not overdue; staleness is inferred from evaluations, never from
`createdAt`), staleness winning over an error, and the stale threshold being
the condition's expected cadence × 2 floored at the 15-minute background
cadence. `ERRORED` covers any settled outcome that is not `Success`, so a
platform kill or a user stop shows up as loudly as a failure. And
`TriggerJournalGrouper` projects a trigger's rows into
day-grouped, relative-timestamped entries for the detail screen. Neither
touches strings or locale — the presentation layer resolves those.

```mermaid
flowchart TD
    Cond["Condition met<br/>(charge edge / poll / tile / share)"] --> Fire[FireTriggerUseCase]
    Fire --> Eval{EvaluateTriggerFiringUseCase}
    Eval -- skip / re-arm --> Done([No run])
    Eval -- fire --> Bound[Resolve bound session<br/>+ record fired/disarm]
    Fire -.->|"one row per evaluation<br/>(fired carries the pre-minted runId)"| Journal[("trigger_evaluations")]
    Bound --> Sched["TaskScheduler.scheduleOneTime<br/>(origin = TRIGGER)"]
    Sched --> Worker[AgentWorker]
    Worker --> Queue["TaskQueueManager → GraphExecutionEngine<br/>(same path as a scheduled task)"]
    Queue --> Notify["ScheduledTaskNotifier<br/>'Trigger fired' / outcome"]
    Queue --> Hitl{SENSITIVE / DESTRUCTIVE tool?}
    Hitl -- yes, unattended --> Park[Park: WAITING_APPROVAL<br/>+ approval notification]
    Park -- approve from notification --> Queue
    Hitl -- no --> Result[Final answer in the bound chat]
    Queue --> Result
    Queue --> Finish["PipelineRunRepositoryImpl.finishRun<br/>(terminal transition)"]
    Finish -.->|"outcome by runId<br/>(origin = TRIGGER only)"| Journal
    Journal --> Health["TriggerHealthEvaluator / TriggerJournalGrouper<br/>→ health badge + detail journal"]
    Journal --> Export["ExportTriggerJournalUseCase<br/>(readAll + render)"]
    Export --> Debug["TriggerJournalDumpReceiver<br/>(src/debug, adb → soak file)"]
    Export --> InApp["Share sheet / SAF document<br/>(any build, explicit user action)"]
```

**Getting the journal out.** The renderer has exactly one caller-facing seam,
`ExportTriggerJournalUseCase`, and both doors go through it: the debug-only
`TriggerJournalDumpReceiver` (adb, during a soak run where the app is never
opened) and the two top-bar actions on the Triggers list, which exist on a
release build as well. Filename and `generatedAt` formatting are shared too, so
the two produce the identical document and one parser reads both — the property
`JournalExportRoundTripTest` pins.

The export is the whole journal rather than the open trigger's slice, which is
why the action sits on the list and not on the detail screen: the questions a
journal is read for span triggers ("was there a day with no evaluation at
all?"). The external-request journal — the entry-surface screen described
earlier in this section — carries the same pair of actions over its own
format, from the same catalog component. Nothing about a *run* travels in either document — the
journals never held it — and no file on the path may import a network client
(`JournalExportNoNetworkKonsistTest`).

---

## 7. Further reading

- [`docs/user-guide.md`](user-guide.md) — using the app as an end user
  (chats, console, pipelines, memory, settings).
- [`docs/faq.md`](faq.md) — short answers to recurring questions, and the
  standing list of what the app deliberately does not do.
- [`docs/troubleshooting.md`](troubleshooting.md) — the failures that have
  actually come up, and what to change for each.
- [`docs/extending.md`](extending.md) — recipes for adding new
  `NodeType`s, `Tool`s, cloud providers, and prompt variables.
- [`docs/code-style.md`](code-style.md) — Kotlin conventions and
  architectural constraints enforced in code review.
- [`docs/testing.md`](testing.md) — testing rules and coverage policy.
- [`docs/api-conventions.md`](api-conventions.md) — concrete
  integration conventions for LiteRT-LM, AppFunctions, MCP, Room,
  DataStore, and JSON parsing.
- [`docs/release.md`](release.md) — release-build playbook (R8 keep
  rules, signing posture, AAB build, APK size breakdown).
- [`SECURITY.md`](../SECURITY.md) — threat model and vulnerability
  reporting policy.
