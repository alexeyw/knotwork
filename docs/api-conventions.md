# API & Integration Conventions

This document collects the cross-cutting conventions that govern how the
codebase talks to its external dependencies — LiteRT-LM, AppFunctions
Jetpack, the Model Context Protocol (MCP), cloud LLM APIs, Room, and
DataStore — plus the error-handling and JSON-parsing patterns shared
across all of them.

For end-to-end recipes (adding a new tool, cloud provider, node type, or
prompt variable), see [`extending.md`](extending.md). For the broader
layering rationale, see [`architecture.md`](architecture.md).

---

## LiteRT-LM (on-device inference)

- Always load the model in a coroutine on `Dispatchers.IO`.
- Expose inference as a `Flow<String>` (token streaming) from the
  repository.
- Implement a `ModelSession` wrapper that holds the native handle and
  exposes `suspend fun generate(prompt: String): Flow<String>`.
- Call `session.close()` from the `ViewModel.onCleared()` and from the
  foreground service's `onDestroy()` to prevent OOM.
- Gate every inference call with a `Mutex` to prevent concurrent session
  access.
- **Never close a `Conversation` while its native work is running.** On an
  early stop, call `cancelProcess()` and wait for `onDone` / `onError` from
  the callback overload of `sendMessageStream` before `close()`. Repeat the
  cancel while waiting: a decode task started after the first cancel does
  not see it. The Flow overload cannot report that native work has ended
  once its collector is gone. `close()` alone does not stop the work: it
  blocks its thread until the model has generated the whole answer. Before
  LiteRT-LM 0.21.0 it crashed the process.
- **The audio encoder always runs on the CPU** (`audioBackend =
  Backend.CPU()`), whatever backend runs the text and the images. A model file
  can restrict the backend of each of its parts, and LiteRT-LM refuses the whole
  load over a mismatch: the Gemma 4 files published before 14 December 2026 allow
  the audio encoder on the CPU only.
- **A load never turns off a mode of the model that is already loaded.** Vision and
  audio are fixed when the engine is built, and `LiteRTLlmEngine.initialize` adds what is
  already on for the same model, under the engine's lock. A caller passes only what it
  needs: read outside the lock, the modes are off while another load is in progress.
- **Whoever deletes or replaces a model file tells the engine**
  (`LlmInferenceEngine.onModelFileChanged`), as `DeleteModelUseCase` and
  `DownloadedModelInstaller` do. It deletes what LiteRT-LM cached for the file — as much
  as the model itself on the CPU, and removed by the library only when a model of the same
  name is loaded — and releases the engine if it still runs the old file. For the life of
  the process LiteRT-LM names the cache after the first file it saw at a path, and it does
  not compare the cached weights with the model's. `LiteRtModelCache` alone knows where
  the cache is and which file belongs to which model; the daily maintenance pass has it
  delete what no model on disk owns.
- **Inside a pipeline run, reach the on-device model only through the node's
  `NodeInference`** (`scope.inference.local(engine, prompt)`), never
  `generateResponseStream` directly. It runs the call on the run header's sampler
  with a seed derived from the run seed and records the full prompt and output,
  which is what makes a run checkable. `generateResponseStream(sampling = null)`
  — the user's sampler and a fresh seed — is for work outside a run only; the
  check of a finished run (`VerifyRunUseCase`) calls it directly with the sampler
  and seed a recorded call holds.
  `LocalInferenceSeamKonsistTest` pins the direct callers.
- Log memory usage before and after model load with `Timber.d`.

```kotlin
// Canonical pattern
interface LiteRtRepository {
    suspend fun loadModel(modelPath: String): Result<Unit>
    fun generate(prompt: String): Flow<String>
    suspend fun unloadModel()
    val isModelLoaded: StateFlow<Boolean>
}
```

---

## AppFunctions (tool calling)

- **Caller-side** discovery and dispatch lives in
  `data/tools/local/LocalAppFunctionManager`. AppFunctions are keyed by
  their qualified name (`"${packageName}/${id}"`) so identical ids
  from different packages can coexist. `ToolRepositoryImpl` merges the
  discovered set into the visible tool catalogue.
- **Callee-side**, every published function is declared on the one entry
  point, `data/tools/local/appfunctions/AgentAppFunctionService` — an
  abstract `androidx.appfunctions.AppFunctionService` annotated
  `@AppFunctionServiceEntryPoint`. The AppFunctions compiler generates the
  concrete service and its dispatch; the app registers that service in its
  manifest (`AppFunctionServiceManifestGuardTest` holds the two in step).
  Do **not** write a manual router or a second entry point, and keep each
  `@AppFunctionDeclaration` a one-line delegation to an injectable class that
  holds the logic. A function carries no `@AppFunctionAccessLevel`: it keeps
  the library's default, `ACCESS_LEVEL_ANDROID_TRUSTED` (any caller allowed to
  hold `EXECUTE_APP_FUNCTIONS`), and a narrower level is a decision of its
  own. Android 16+ only. The recipe for a new function lives in
  [`extending.md`](extending.md) §2.5.
- **`AppFunctionDataCodec` is the single point of serialization.** Every
  conversion between the LLM-emitted JSON argument string and the typed
  `AppFunctionData` consumed by `AppFunctionManager.executeAppFunction(...)`
  goes through
  [`AppFunctionDataCodec`](../app/src/main/java/app/knotwork/android/data/tools/local/AppFunctionDataCodec.kt).
  Likewise for the response: `ExecuteAppFunctionResponse` → flat JSON
  for the agent's observation log. Do not hand-roll `JSONObject`
  walking in callers — the codec is the source of truth for type
  coercion rules and `IllegalArgumentException` boundaries.
- **`ToolRepository.getRisk(name)` is the single source of truth for
  HITL.** The gate (`ToolInvocationGate`) consults it once per
  invocation. The risk resolves through three layers:
  built-in defaults (`search_tool` → `READ_ONLY`,
  `schedule_task` / `delegate_task` → `SENSITIVE`), per-tool overrides
  for discovered AppFunctions (keyed by tool name) and for MCP tools
  (keyed per server by the `mcp:<sha8(serverUrl)>:<toolName>` id, so the
  same tool name on two servers stays two decisions) via
  `ToolSettings.setToolRiskOverride`, then `SENSITIVE` as the
  conservative fallback. The override is the user's voice, never the
  server's — MCP's `readOnlyHint` / `destructiveHint` annotations are
  deliberately not consulted, since a server able to declare its own
  tools read-only could walk straight past the gate.
- **Which risks ask is `ToolApprovalPolicy.requiresApproval(risk)` —
  written once, interpreted nowhere else.** `AllCalls` asks for every
  call, `SensitiveOrDestructive` (the default) for `SENSITIVE` and
  `DESTRUCTIVE`, `NeverPrompt` for `DESTRUCTIVE` only: **no policy quiets
  a `DESTRUCTIVE` call.** The one control that removes its prompt is
  *Block destructive tools*, and it refuses the call instead of running
  it. A node's `alwaysConfirm` (TOOL and SKILL — the node types that
  dispatch tools) is ORed on top and can only add a prompt;
  `ToolInvocationGate.dispatch` takes it without a default, so a new node
  type that dispatches tools has to pass its own. The legacy
  `requires_user_confirmation` DataStore key is a migration input only.
- **An approval answers a request, never a session.** The gate mints a
  `requestId` for every request it raises; the chat card, both
  notifications and the parked record carry it, and every answer goes
  through `SubmitApprovalDecisionUseCase`, which settles only the request
  it names. A parked request and a live one coexist in one session, so
  "whatever the session is waiting on" is not an address. A new answering
  surface carries the id; a new caller of `resumeWithApproval`,
  `executeTool` or `invokeByName` fails `HitlDispatchKonsistTest`.
- **A recorded answer applies only to the call it answered.** A run resumed
  from its parked record applies the user's decision only when the
  re-resolved call has the same name and arguments and — for an approval —
  the same risk as the card the user saw. Anything else raises the question
  again, whatever the policy: a quiet policy never settles a question that
  was already asked. A denial applies at any risk.
- **The arguments the user approves are shown as the call receives them.**
  Every approval surface lays the argument string out through
  `ApprovalArguments` (`presentation/common`, on `JsonLayout`): whitespace
  between tokens changes, nothing else — no escape, number spelling or
  repeated key — and text that is not JSON is shown as it came. Never
  re-serialise arguments for display: `org.json` writes `/` as `\/` on
  Android and reads `1.50` as `1.5`. A character that would not show is
  written as its `\uXXXX` escape. `JsonLayoutLosslessTest` holds the layout,
  `JsonDisplayGuardTest` the presentation files that use `org.json`.

```kotlin
enum class ToolRisk { READ_ONLY, SENSITIVE, DESTRUCTIVE }

interface Tool {
    val id: String
    val risk: ToolRisk
    val description: String
    suspend fun execute(args: Map<String, String>): ToolResult
}
```

---

## Model Context Protocol (MCP)

- The MCP client lives in the `data/mcp` package.
- Live connections have exactly one owner: the `@Singleton`
  `McpConnectionPool` (`data/mcp/`), keyed by server URL and holding the
  config each client was connected with. `McpServerRepositoryImpl` (Tools
  screen health + TTL tool-list cache) and `ToolRepositoryImpl` (the
  agent's calls) both go through it. Never add a second pool: when these
  two each kept their own, the health indicator described one session
  while the agent used another. The pool's per-URL lock is held only
  across connect / invalidate — never while a caller uses the client, or
  concurrent tool calls to one server would serialise behind it.
- The one MCP connection outside the pool is a **connection check**
  (`KoogMcpConnectionChecker`): a form being edited is not a saved server, so
  the check connects a throwaway client with the form's values, lists the tools
  and disconnects. Through the pool it would replace the live connection of the
  server being edited with one built from unsaved values.
- Connections are lazy: they open on first use and stay in the pool between
  runs, until the server's settings change, the server is removed or loading
  its tool list fails.
- **A session the server closed is replaced in the pool, once.** A
  Streamable-HTTP server answers a closed session's id with `404` (MCP
  2025-11-25, *Session Management*), and neither the SDK's client nor Koog opens
  a new one. `KoogMcpClient` turns that answer into `McpSessionExpiredException`
  — by the status code of the SDK's transport error, never by message text, and
  only when the request carried a session id. `McpConnectionPool` then replaces
  the connection while it is still the one that failed and repeats the request
  once (`withSessionRecovery`, or `Session.recovering` under the lock). The
  server refused the request unrun, so the repeat cannot double a side effect.
  No other failure is repeated, nothing is retried a second time, and a
  connection the pool dropped is not revived.
- **The Tools screen asks the connection the agent uses.** A cache miss or a
  refresh sends `tools/list` over the live connection (`McpClient.refreshTools`),
  through the same recovery, and a cached list answers only while the pool still
  holds the connection it came from.
- Every MCP call is wrapped in `try`/`catch` that **re-throws
  `CancellationException` from a dedicated first catch clause** and maps all
  other failures to `ToolResult.Error`. `runCatching` is never used around
  these (suspending) calls — it would swallow cancellation; see
  [code-style.md](code-style.md) § Coroutines & Flow.
- Every network round-trip carries an **explicit deadline applied in our own
  code**: `withTimeoutOrNull` around the call inside `KoogMcpClient` — 60 s for
  a tool call (matching the cloud-LLM budget below), 30 s for the connect
  handshake. Ktor's `HttpTimeout` plugin is deliberately **not** used for them (it
  only keeps the socket's read timeout above ours and gives up an unopened
  connection after 10 s, well before the handshake deadline): it does
  not apply to MCP's SSE-framed response path, so installing it removes the
  engine's own socket timeout without supplying a replacement and leaves the
  call unbounded. `withTimeoutOrNull` rather than `withTimeout`, because a
  timeout surfacing as a `CancellationException` would propagate past the
  tool-error mapping and cancel the entire run.
- **A connection that did not open is explained, never prevented.** From Android 17
  on, the system silently drops an app's connections to the local network until the
  user grants `ACCESS_LOCAL_NETWORK`. Every client the app builds for a server the
  user names installs `localNetworkDiagnosis` (Ktor) or calls `explain` (OkHttp),
  which turns such a failure into `LocalNetworkBlockedException`; a new client does
  the same. The permission is requested only through `LocalNetworkPrompt`, from an
  action the user started, and the action goes on whatever the answer: traffic
  through a VPN is not guarded, and an address cannot tell. Ask
  `LocalNetworkAccess`, never the permission itself — before Android 17 it does not
  exist and reads as denied.
- **One server per tool name.** Which server answers a name is decided by one
  rule, `McpToolRouting` in the domain layer, and read everywhere — the agent
  catalogue, `ToolRepository.getRisk`, `executeTool` and the Tools screen. A
  local tool (built-in or AppFunction, disabled included) owns its name;
  otherwise the first server in the user's order with the name switched on
  serves it, and every other entry is left out of the catalogue. There is no
  failover to another server after an error. The gate passes the risk it
  decided on (`ToolExecutionContext.gatedRisk`) and the dispatch refuses a call
  whose serving server's risk no longer matches. Never pick an MCP server for a
  name any other way: `McpRoutingMatrixTest` runs every routing state of two
  servers and fails a second resolver.
- **Everything a server sends is bounded in `KoogMcpClient`**, the one place
  that covers both the agent and the Tools screen: a name outside the MCP
  naming rule is not published (nor callable), descriptions are clamped, the
  catalogue is capped by tool count and rendered size, and a result (or an
  error message sent instead) is cut at the user's `httpToolMaxResponseBytes`
  budget with a marker. Read MCP content
  through the client, never around it.
- **MCP credentials** (Bearer tokens, Basic passwords, API-key values) **and
  custom headers** are stored in the **Keystore-backed encrypted store**, keyed
  per server by a hash of its URL — never in the plain `mcp_servers_json`
  DataStore entry, which holds only non-secret metadata (URL, transport, name).
  Headers count as secret whole: the form invites an `Authorization` row. Auth
  and headers kept inline by earlier releases are migrated into the encrypted
  store on first read — the encrypted copy committed before the inline one is
  stripped — and a stored secret's parse error is logged by type only (on
  Android a `JSONException` message carries the whole input).

---

## Cloud LLM APIs (OpenAI / Anthropic / Google / DeepSeek / OpenRouter / Groq / Ollama / OpenAI-compatible server)

- All cloud providers implement the domain interface
  `CloudLlmClientFactory` (data-layer impl: `KoogClientFactory`).
- **Every client that carries model traffic asks `ModelNetworkGate` before it is
  built** — the chat clients in `KoogClientFactory` and the network embedding
  providers alike. The gate applies the *Block network from local model*
  restriction (hosted providers refused; a server the user runs — Ollama, an
  OpenAI-compatible server — only at `localhost` or a private IPv4 or IPv6 literal,
  whatever the scheme — see [architecture.md](architecture.md) §4.4) and, for such a
  server, the cleartext rule. A model client that skips it breaks the
  restriction silently: the Ollama chat client and both embedding providers once
  did. Name the cause of a `null` client with
  `CloudLlmClientFactory.unavailabilityOf`, never by re-reading settings.
- **Every model client runs on `KoogTransportFactory`**, which applies the same
  two rules to every hop the client sends — redirects included — and records the
  `Retry-After` of an error answer for the retry policy. Build a new client on the
  `http` factory `KoogClientFactory` passes in, never on a Ktor client of its own:
  the gate judges only the address the user entered, and a server can redirect.
- **A provider reached through the OpenAI API is Koog's own OpenAI client**, built
  in `OpenAiCompatibleClients` — OpenRouter and Groq at fixed addresses, a server
  the user runs at the address they enter (with `/v1`; paths relative to it) and
  with no `Authorization` header when it has no key. No further Koog module.
- **An offered cloud model is Koog's constant or a `ProviderPageModel`**
  (`data/engine/`): a copy of the closest constant for a model Koog does not name
  yet, with the provider's page and the day it was read. `AnthropicClients` adds the
  Claude ones to Koog's id table, without which its client refuses them.
  `CloudModelListGuardTest` fails once Koog declares the model
  ([static-analysis.md](static-analysis.md#cloud-model-list-guard-cloudmodellistguardtest)).
- **Claude is asked for an answer as long as the model can write.** Anthropic's
  API has no default length — every request names `max_tokens` — and Koog's client
  names 2048 when its caller names nothing. A model's thinking counts towards that
  number, and an answer that reaches it ends normally, so the first part was taken
  for the whole. `AnthropicClients` builds the client that sends the model's own
  limit (`LLModel.maxOutputTokens`) unless the caller names one; build a Claude
  client only there. `AnthropicAnswerLimitEndToEndTest` reads the number off the
  request for every Claude model the app offers. The other providers accept a
  request without the number and apply a default of theirs; neither Koog nor the
  app names one for them.
- **A connection check is a run's request without the run.**
  `KoogProviderConnectionChecker` asks for the model list once, on the transport
  and deadlines a run uses — no retry policy, no prompt. OpenAI, Anthropic, Google
  and DeepSeek are asked by the client `KoogClientFactory` builds. A provider
  reached through the OpenAI API is asked at its client's address, path and
  `Authorization` header, and only `data[].id` of the answer is read: Koog's own
  decoder refuses a list without `created`, as LM Studio sends it. OpenRouter's key
  is checked first at `/api/v1/key`: its model list answers any key, or none. What
  stops a check before it sends is
  `ConnectionPreconditions` (domain), which the settings form reads too, so a Test
  button never promises what the check refuses.
- **The gate also owns one tool.** `search_tool` asks
  `ModelNetworkGate.networkToolRefusal` before it opens its connection, and
  `ToolRepositoryImpl` withholds it from the catalogue while the restriction is
  on. MCP and `http_request` stay outside — they are opt-in and each has its own
  control, which `search_tool` does not. A new built-in tool that reaches the
  network on its own belongs behind the same call, and behind an entry in
  `NetworkEgressInventoryKonsistTest`.
- API keys are stored in **the Keystore-backed encrypted store only**
  (`KeystoreBackedPrefsStore` — AES-GCM under a dedicated Android Keystore
  key; see [architecture.md](architecture.md) §5.2) — never in plain
  DataStore, log files, exported pipelines, or anything committed to the
  repository.
- The **Hugging Face access token** used to install gated models from the
  Discover screen lives in the **same Keystore-backed store** (keyed
  `hugging_face_token`), never in plain DataStore. It is attached by the
  downloader from the request's own URL — `https` and host `huggingface.co`, by
  equality — never from "a token is saved": the Hub's CDN redirect needs no token
  (OkHttp drops `Authorization` on a host change), and a pasted URL for any other
  host never gets it. Discovery browsing and metadata calls are anonymous.
- **Every cloud client carries an explicit `ConnectionTimeoutConfig`** — one shared
  value, `CloudClientTimeouts.CONFIG`, passed by `KoogClientFactory` and
  `OpenAiCompatibleClients` (chat) and `DefaultKoogEmbedderFactory` (embeddings), and
  required at every construction site
  by `KoogClientTimeoutKonsistTest`: 60 s socket, 30 s connect, 900 s request. The socket value
  is the load-bearing one because Ktor applies it *per read* — it bounds how long
  the provider may stay **silent**, not how long a healthy answer may take, so a
  long streaming reply is never cut short for being long. Do not "simplify" this
  to a single overall timeout. Leaving the config off is not neutral: Koog's own
  default is 900 s for both request and socket, measured to hold a node for
  900 033 ms against a stalled provider.
- **A stream that ends without a finish reason is a failure, not an answer.** The
  OpenAI-compatible clients end a dropped stream normally and simply omit the
  finish reason, so the only signal that a reply was truncated is the absent
  `StreamFrame.End.finishReason`. Every caller that turns a cloud stream into an
  answer — the Cloud node, a structured step on a cloud model, `delegate_task` —
  asks one rule, `CloudStreamEnd` in the domain layer, and rejects such a
  response instead of forwarding a half-written answer;
  `CloudStreamEndCallersGuardTest` fails a new reader of `executeStreaming` that
  does not. The check is per provider and
  enabled only where the behaviour was measured — Koog's Ollama client never
  emits a finish reason at all, so enabling it there would fail healthy runs.
  On OpenAI it also depends on the model: Koog sends a model that supports only
  the Responses API (the Codex and Pro lines) through that API, whose complete
  answers end without a finish reason, and fails a cut Responses stream itself.
  The check applies there to Chat Completions models only.
- **A finish reason is read, not only looked for.** `CloudStreamEnd.of` says how
  an answer ended. One the provider declined or broke off is a failure, like a
  cut one. One that stopped at a length limit is delivered by the Cloud node with
  a note in the chat (`LengthLimitNotice`) and the console, returned by
  `delegate_task` as `Partial:`, and rejected where a whole answer is needed. A
  reason the app does not know lets the answer through and is told. When a
  provider documents a new reason, add it to the rule and to
  `CloudAnswerEndEndToEndTest`.
- **Provider error text is scrubbed before it is shown, logged or stored**
  (`CloudErrorSanitizer`). Google authenticates by query parameter, so its
  transport errors arrive carrying the API key; credentials must never reach the
  run console, the run trace or logcat. An executor that calls a provider scrubs
  its own error (`sanitize(e)`) and logs the scrubbed message, not the
  throwable. The engine redacts again as a backstop (`redactSecrets`) — a
  backstop, not a licence to skip the first step. The crash-reporting tree
  sends no error text at all: an error's type and stack frames, and the
  call site's message template (see `code-style.md` § Logging).
- Use the unified `CLOUD` pipeline node with a `provider` parameter — do
  not add per-provider node types to the pipeline graph.

---

## Room database

- Every DAO method that returns a `Flow` must be annotated with `@Query` —
  no magic.
- Use `@Transaction` for operations that touch multiple tables.
- Database migrations must be explicit
  (`Migration(oldVersion, newVersion) { ... }`). Auto-migrations are
  allowed for additive changes only.
- A schema bump adds one file, `data/local/migrations/Migration<old>To<new>.kt`,
  declaring `MIGRATION_<old>_<new>`, and appends that constant to
  `ALL_MIGRATIONS` — the only list the database builder registers.
  `AppDatabaseMigrationChainTest` fails on a gap in the list or a list that
  does not end at the schema version.
- Commit the schema Room exports for the new version (`app/schemas/`).
  `MigrationStepGuardTest` runs every step of the list on real SQLite and
  validates what it leaves against the exported schema of its target
  version, so a new step is covered as soon as it is listed — and fails the
  build without its schema. Data preservation is a test of its own per
  migration.
- Always inject a `CoroutineDispatcher` into `DataSource` classes so they
  remain testable.

---

## DataStore (settings)

- One `DataStore<Preferences>` for the whole app (file `agent_preferences`,
  provided by `AppModule`); every settings section shares it. A second
  instance over the same file throws, and a second file leaves existing
  installs' values behind.
- Code reads settings through the section interfaces in
  `domain/repositories/` (`GenerationSettings`, `MemorySettings`,
  `ToolSettings`, …) and depends on the section it reads, never on the
  `SettingsRepository` composite (`SettingsCompositeConsumersTest`). Every
  class that implements a section is a class-level `@Singleton`
  (`SettingsSingletonScopeTest`): a scope on each `@Binds` alone builds one
  instance per binding.
- A shipped key's name and type never change — the stored value would be
  lost. A new key is added to `PreferenceStorageSnapshotTest`.
- All preference keys are `object`s in a `PreferenceKeys` companion
  object.
- Wrap `DataStore.data` collection in a `catch` operator to handle
  `IOException`.

---

## JSON parsing

- Use `org.json.JSONObject` or `kotlinx.serialization` — **never** manual
  string parsing.
- Always handle `JSONException` and map it to a typed error result.
- Tool arguments from LLM output have no shared parser. The call envelope is
  extracted by `ToolCallParser` (and by `ToolNodeExecutor` through
  `StructuredOutputGate`), both on `JsonPayloadExtractor`; each
  `LocalToolExecutor` then reads its own fields with `org.json`. Catch
  `JSONException` in the executor and answer with an error, as
  `HttpRequestExecutor` does. Most executors still let it reach
  `ToolInvocationGate`, which hands it to the model as a failed call: the run
  goes on and nothing executes.

---

## Error handling

- All repository methods return `Result<T>` (`kotlin.Result`) or emit a
  `sealed class` state hierarchy.
- **Never** propagate raw exceptions to the presentation layer.
- Log every error with `Timber.e(throwable, "Context message")`.
