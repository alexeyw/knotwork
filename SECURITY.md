# Security Policy

This document describes the security posture of **Knotwork**, an on-device AI
agent for Android: what data the app handles, how it is protected, what is sent
off-device when the user opts in to crash reporting, and how to report a
vulnerability you discover.

The project is currently a **pre-release (0.16.0)** and is published primarily
for review and experimentation. There are no stability guarantees for storage
formats, APIs, or persisted data across versions.

---

## Supported Versions

Only the latest release line is supported. As a solo pre-release project there
are no maintained back-release branches or long-term-support tags; fixes land on
the current `0.16.x` line and on the latest commit on `main`.

| Version            | Supported          |
|--------------------|--------------------|
| `0.16.x` (latest)  | :white_check_mark: |
| `< 0.16.0`         | :x:                |

---

## Threat Model

The agent is designed around the principle that **sensitive user data stays on
the device** unless the user has explicitly configured an outbound integration
(such as a cloud LLM provider). The following protections apply to local
storage and credentials:

### Local database (at-rest encryption)

- The Room database `agent_database.db` is encrypted with **SQLCipher**
  (`net.zetetic:sqlcipher-android`), wired through Room via
  `SupportOpenHelperFactory`.
- The encryption protects the contents of all tables that may hold material
  derived from user input or model output:
  - `chat_messages` — user messages and model replies.
  - `chat_sessions` — chat metadata and pipeline bindings.
  - `memory_chunks` — fragments of long-term agent memory extracted from
    prior conversations, and `memory_chunk_history` — the earlier texts of
    fragments a newer statement replaced.
  - `trace_steps` — the persistent pipeline-run trace: per-node inputs and
    outputs (with their SHA-256), console events, and resolved long-term-memory
    snapshots recorded while a run executes (this is what console replay and
    checkpoint resume read back).
  - `model_calls` — every call a run made to a model: for an on-device call the
    full prompt the model read (chat history and memory included, as far as the
    step used them) and its full answer, with the seed, sampler, model-file
    checksum, backend and context window that produced it; for a cloud call only
    the provider and model. Deleted with its run.
  - `pipeline_runs` — persistent run records, including the original user
    prompt of each run, per-node progress markers and the run header (seed,
    sampler, app and runtime versions, device).
  - `pending_interactions` — parked human-in-the-loop requests for runs that
    wait in the background: each record stores the staged **tool name and the
    exact arguments** awaiting approval (or the clarification question), so
    they are protected at rest like the conversation that produced them.
  - `background_prompts` — the prompt of every queued background run: a
    `schedule_task` instruction, a trigger's prompt, a request from another app.
    The background runtime (WorkManager) keeps its queue in an unencrypted
    database of its own, so it is handed only an id; the prompt stays here.
    A task scheduled by an earlier release carried its prompt in the runtime's
    store; a recurring one moves it here at its next run, and a one-time one
    runs once and is pruned.
- The SQLCipher passphrase is a **32-byte random value** persisted in a
  Keystore-backed encrypted store: each value is encrypted with AES-256-GCM
  under a dedicated, non-exportable key held in the Android Keystore, and
  every ciphertext is authenticated against its storage slot so blobs cannot
  be swapped between entries. (Earlier releases used the now-deprecated
  `EncryptedSharedPreferences`; it was replaced — together with the
  `androidx.security:security-crypto` dependency — by this direct Keystore
  wrapper, removing the intermediate wrapped-keyset file and its corruption
  modes. As permitted by the pre-release storage policy, there is **no data
  migration**: an install upgraded across this change boots into the startup
  recovery screen, where the only path forward for the old database is the
  explicit wipe, and previously saved API keys must be re-entered.)
- **The passphrase is generated only while no database file exists yet, and
  is never regenerated once one does.** While a database is present, any
  failure to read the stored passphrase — unopenable preferences, a missing
  or malformed entry, or a key/file mismatch after the database was restored
  from another install — raises a typed error that routes to a dedicated
  startup recovery screen. That screen offers **Retry** (keystore failures
  are often transient) and an explicit **Erase data** action behind a
  typed confirmation; the app never wipes, re-keys, or silently recreates
  the passphrase store on its own while user data could be orphaned by it.
  The passphrase is read lazily at the first real database open — never
  during dependency injection — so a failure always surfaces where the UI
  can handle it.
- **What Erase data erases.** The database and its passphrase first; then,
  only once the database is gone, the agent workspace, the stored image
  attachments, every temporary copy in the app cache, and every queued
  background run — scheduled tasks and runs from triggers and other apps —
  together with the runtime's record of finished ones. It keeps settings,
  saved cloud API keys, the Hugging Face token and MCP credentials: they still
  work on the device where the database failed, and the dialog says they are
  kept. If the database cannot be deleted, nothing else is touched.
- The store holding **cloud API keys** (and the Hugging Face token)
  intentionally keeps the opposite, availability-first recovery: a value that
  can never be decrypted again — its Keystore key is gone, or it does not
  authenticate — is treated as unset and dropped. Unlike the database
  passphrase, keys can simply be re-entered by the user, so availability wins
  over preservation there. A Keystore failure that may pass drops nothing: the
  key reads as unset for now and is read again on its next use.
- The app does not retain any plaintext copy of the passphrase.
- **Schema migrations preserve data on upgrade.** Every schema-version bump is
  backed by an explicit Room `Migration` registered through `addMigrations(...)`;
  the destructive-recreation fallback on upgrade has been removed. An in-place
  upgrade therefore keeps all local data — chats and metadata (`chat_messages`,
  `chat_sessions`), long-term memory (`memory_chunks`), pipeline run traces
  (`trace_steps`, `model_calls`), **custom pipelines** (`pipelines`, `pipeline_nodes`,
  `pipeline_connections`), and **saved presets and prompt templates**
  (`pipeline_presets`, `prompt_presets`, `prompt_templates`). Every migration
  step from the oldest exported schema (v23) on is validated against the schema
  exported for its target version in the build gate, and a `MigrationTestHelper`
  regression suite on the emulator checks data preservation and the whole chain.
- **Residual pre-1.0 caveats.**
  - *Downgrade.* Installing an **older** build over a newer database recreates
    it empty (`fallbackToDestructiveMigrationOnDowngrade`), since forward
    migrations cannot reverse a schema. Avoid downgrading if you want to keep
    local data.
  - *Legacy plaintext dev databases.* Unencrypted databases from pre-SQLCipher
    development builds (which predate the public release) are not supported and
    cannot be opened. This affects only such dev installs, never a released
    version.

  Both are data-loss / availability concerns, not confidentiality ones —
  discarded rows are destroyed, never exposed. If you must downgrade, export
  anything you want to keep first: chats and long-term memory through their
  in-app export actions, and any custom pipelines / saved presets via the
  pipeline-library and preset JSON-export actions.

### Backup and device transfer

Nothing the app stores leaves the device through Android's cloud backup or a
device-to-device transfer: `android:allowBackup` is off, and the data
extraction rules exclude every storage domain from both. The transfer rules
matter on their own, because on some devices `allowBackup="false"` does not
stop a transfer.

None of it would be usable elsewhere anyway. The database and the secret
stores are sealed under Keystore keys that never leave the device, so a copy
only lands the new install on the recovery screen, and the model files are
found through the database. What is readable as is — attachments, the agent
workspace, settings — is what must stay on the device; those three
directories are also excluded by name. A new device starts empty, unless you
restore a backup you made yourself (below).

The one way the data leaves is a backup you make yourself: Settings → Privacy
→ *Backup & restore* → **Back up** writes one file to a place you pick in the
system's *Create document* screen. The app opens no connection to do it; a
cloud drive you pick uploads the file as it would any other.

- **Locked with your password.** Argon2id (64 MiB, 3 passes) derives the keys
  from it, and AES-256-GCM seals the content in authenticated chunks — the
  [format](docs/backup-format.md) is public. The password must be at least 12
  characters. The app keeps it only while the *Back up* or *Restore* screen is
  open, never writes it to storage or a log, and it cannot be recovered. The
  fields are marked as a password, so a password manager may offer to keep it
  and to fill it in.
- **The database travels under a key of its own.** The archive carries a copy
  of the database encrypted with 32 random bytes made for that archive alone,
  stored inside the encrypted content. The phone's own database key never goes
  into a backup.
- **Secrets only when you ask.** Cloud API keys, the Hugging Face token and MCP
  sign-ins and headers go in only when *Include API keys and sign-ins* is
  ticked; it starts unticked every time. Anyone holding the file and the
  password can then use them, and the result screen says so. Server addresses —
  cloud providers' and MCP servers' — always travel, so a token written into an
  address goes with it whether the box is ticked or not.
- **What the format does not hide.** The open header names the app version
  that wrote the file, its flavour, the database schema version, when it was
  written, the estimated content size and the key costs, and the file's length
  gives away the size of the content
  ([details](docs/backup-format.md#what-the-format-does-not-hide)).
- **Unfinished files are deleted where the place allows it.** A cancelled or
  failed backup deletes its file; where the place you picked refuses, the screen
  names the file for you to delete. A file cut short by the app being closed is
  deleted at the next start — silently, and only if the place still lets the
  app delete it.
- **A restore changes nothing until you confirm.** *Restore from file…* reads
  the whole file with its password into a staging folder inside the app's
  private storage: every chunk is authenticated, the database is checked, keyed
  to this phone's own database key and brought to this build's schema there. Its
  secrets — when it carries any — wait in a Keystore-backed store of their own,
  never in plain text. The summary then says what comes in and what this phone
  loses, and only typing the confirm word replaces anything; the app restarts to
  finish. A check you cancel or a summary you close deletes the staged copy, and
  one left by leaving the screen is deleted at the next start. Once applied, the
  backup's secrets replace this phone's entries of the same name — the phone's
  other keys and sign-ins stay, so a restore does not clear them — and the
  staging store is destroyed.

### Agent file workspace (at-rest)

The agent has a small private **workspace** — a single jailed directory
(`files/agent_workspace/` inside the app's private `filesDir`) that the file
tools (`read_file`, `write_file`, `edit_file`, `append_file`, `delete_file`,
`list_files`, `find_files`) read from and write to, and that the **Files**
screen surfaces to the user. Its at-rest posture is deliberately **weaker than
the database's**, and this is the honest statement of that trade-off:

- The workspace lives in app-private internal storage, so it is protected by
  the device's **file-based encryption (FBE)** — the OS-level encryption that
  covers every app's private data while the device is locked and the user has
  not yet authenticated after boot. It is sandboxed from other apps by the
  standard Android app-data permission boundary.
- It is **not** additionally encrypted with SQLCipher the way the Room
  database is. The database holds structured rows behind a single open
  helper, which makes a transparent cipher layer cheap and natural; the
  workspace holds arbitrary user/agent files streamed through file tools and
  exported to other apps, where a second application-level cipher would add
  cost and friction (every import/export/share would have to encrypt and
  decrypt) for protection that overlaps what FBE already provides. So
  workspace contents are protected by FBE and the app sandbox, **but not by
  the app's own SQLCipher key** — a meaningful difference if your threat model
  assumes an attacker who can read app-private storage on an unlocked,
  post-authentication device (which is already out of scope below, but is
  called out here so the asymmetry is not a surprise).
- The single canonicalisation gate (`AgentWorkspace.resolve`, which every
  other workspace operation funnels through) is the integrity boundary: every
  relative path a tool supplies is resolved and checked for containment, so a
  `../` traversal, an absolute path, or a symlink pointing out of the
  directory is refused with a typed `WorkspaceError.PathOutsideWorkspace`
  before any file is touched. A tool can therefore only ever read or write
  **inside** the workspace, never the rest of the app's private storage.
- **Sharing hands over a copy, never the workspace.** The Files screen's
  **Share** stages a copy of the file in the app cache and grants the receiving
  app read access to that copy only. Deleting the file deletes its copies; any
  other copy is removed once it is an hour old, by the next share or by the
  daily maintenance pass — never earlier, so one share cannot take another
  share's file away from an app that is still reading it. The maintenance pass
  runs only while the phone is charging and idle, so without a later share a
  copy can outlive the hour by more than a day on a phone that rarely is.
- A path the filesystem cannot take — a NUL byte, a directory level that is a
  file, or a name it rejects — is refused with `WorkspaceError.InvalidPath`
  instead of an exception. A write that would **create** a file also needs a name
  without control characters, line breaks or half of a surrogate pair, at most
  242 bytes per name and 512 bytes per path. Imports replace such
  characters with `_`; a file named before this rule can still be read and
  deleted, and the file listings the agent reads show its control characters
  escaped, so a name cannot add a line of its own to a listing.
- The workspace is **not** in Android backup or device transfer (see
  *Backup and device transfer*), and **Erase data** on the recovery screen
  deletes it.

### Workspace quotas (availability control)

Two size quotas and a per-read budget bound how much an autonomous — possibly
injected or looping — agent can consume; they protect **availability**, not
confidentiality:

- A **per-file limit** (default 5 MB, `WorkspaceError.TooLarge`) and a
  **workspace-wide total limit** (default 100 MB, `WorkspaceError.QuotaExceeded`,
  pre-checked before any bytes are committed by the atomic stage-and-rename
  write) keep a runaway `write_file` loop from exhausting device storage. User
  imports through the Files screen are charged against the same limits.
- Bytes are not the only cost: a directory counts none and a tiny file almost
  none. So the workspace also holds at most **10,000 entries** (files and
  directories together, also `QuotaExceeded`), and a directory never outlives
  its contents — deleting a file removes the directories it empties. The count
  walks the directory without following symbolic links, the same walk the
  listings use.
- `find_files` matches its glob without backtracking, so a glob's cost grows with
  its length times the path's, not exponentially; globs over 256 characters are
  refused.
- A **per-read token budget** (default 2000 tokens) truncates `read_file`
  output so a single large file cannot blow out the local model's context
  window. The same budget cuts every other tool result (an `http_request`
  response, an MCP result) where it becomes a prompt for the on-device model:
  in the *Tool Results* block, as the *Previous Node Output* it forwards, and
  as a tool's record in the chat history a node replays. A note says how much
  was left out. A TOOL node counts too, since its input is the prompt the
  model turns into the tool's arguments; a node given a cloud provider gets
  tool results whole. The **response budget** (1 MB default) bounds what the
  app reads and keeps of one `http_request` response or MCP result, far more
  than any on-device context. Both limits are user-tunable.
- **MCP servers are bounded where their content enters the app** (`KoogMcpClient`).
  A tool result — and the text of an error the server returns instead — is cut
  at the same user-tunable budget as an `http_request` response, with a marker
  saying so. A server's catalogue — which reaches the
  system prompt of every run, called or not — publishes at most 256 tools and
  256 KB of names, descriptions and parameter schemas, with each description
  clamped to 4 096 characters; a tool whose name breaks the MCP naming rule is
  not published, and an unpublished tool cannot be called. The cut bounds what
  the chat history, the run and later prompts carry, not what the transport
  buffers while decoding a response: on the wire the only bound is the 60 s
  call deadline.

### Run-history retention (mitigating control)

Pipeline runs and their traces accumulate content **derived from user
input** — prompts, per-node inputs/outputs, tool observations — for as long
as the rows exist. Encryption protects them at rest; retention bounds how
much of that derived content exists at all:

- A daily maintenance pass (WorkManager, charging + idle) deletes finished
  runs that fall outside the **last N runs per chat** window or exceed the
  **maximum age**, together with their traces. Both limits are user-tunable
  in **Settings → Privacy** (defaults: 20 runs per chat, 30 days).
- Only runs in a settled, terminal state are eligible. A run parked on a
  background approval or clarification is never removed by retention while
  it waits; its lifetime is bounded separately by the **approval window**
  (default 24 hours), after which it is failed and becomes a regular
  retention candidate.
- Deleting a chat session removes its runs and traces immediately,
  independent of the retention schedule.

### Automation triggers and entry surfaces (background execution)

The agent can now start a pipeline run **without an interactive prompt**: an
**automation trigger** fires a bound pipeline when a device condition is met, the
OS **entry surfaces** (a share target and a Quick Settings tile) start one from
outside the app, and the **external-automation contract** lets another app on the
device ask for one by broadcast. Autonomous, possibly-unattended execution is a
new risk surface, and the design constrains it deliberately:

- **Low-sensitivity conditions by default.** A trigger fires on a **time
  schedule** (every N, or daily at a set time), the device **starting to
  charge**, or **gaining network / Wi-Fi connectivity**. In their default form
  none of these requires a runtime permission, and none reads user content or
  location to make its decision — the trigger evaluator sees only a charging
  flag, a connectivity flag, and the clock. They reveal nothing about the user
  beyond the fact that a schedule elapsed or a hardware state changed.
- **Wi-Fi SSID scoping is opt-in and gated on location.** A Wi-Fi trigger can
  optionally be narrowed to specific network names (SSIDs) so it fires only on,
  say, home or office Wi-Fi. Because Android treats the connected SSID as
  location-derived, this is the one trigger feature that needs a runtime
  permission (`ACCESS_FINE_LOCATION`), and it is requested **only** when the user
  adds an SSID in the editor — never for the default network condition. The SSID
  is used solely for the on-device match: it is never persisted beyond the
  trigger's own condition, never logged, and never leaves the device. If the
  permission is not granted the SSID reads back as unknown and an SSID-scoped
  trigger simply never fires (fail-safe, never fail-open).
- **High-sensitivity conditions are deliberately deferred.** Conditions that
  would require privileged, content-bearing access — a
  **NotificationListenerService** (reads every notification on the device),
  **geofencing / location**, and **SMS** — are intentionally **out of scope for
  this release**. They are higher-value automation but a much larger privacy and
  attack surface (each is a standing read into sensitive user data), so they are
  held back rather than shipped behind a checkbox. This is a design boundary, not
  an oversight; if they are added later they will get their own threat-model
  entry and an explicit, revocable consent.
- **Inert until the user binds a pipeline.** A trigger, the share target and the
  tile all do **nothing** until the user explicitly points them at a pipeline —
  the privacy-first default. An unbound trigger never fires. Deleting a pipeline
  switches its triggers off and clears the share target, the tile and the default
  that named it, and a share or tile whose binding names a pipeline that no longer
  exists — say after *Erase data*, which keeps settings — does nothing, so a
  dangling automation can never wake and run an unintended graph. A binding is to
  a pipeline's identity, not to its steps: **importing a file with Replace** keeps
  the identity, and with it every binding — the trigger, the share target, the
  tile, the default pipeline, the chats and the pipelines that call it all run the
  imported steps afterwards. That is by design (it is how an updated pipeline
  keeps working), so the Replace confirmation names the pipeline already in the
  library and lists each of those bindings before anything is written. A file
  imported under the id of a pipeline that was deleted asks the same way: the
  chats, triggers and calling pipelines that still name that id are listed, and
  importing as a copy — the default — leaves them alone.
- **What another app can reach without asking.** Three components are exported
  without a permission. The launcher activity (`MainActivity`) only navigates: a
  caller can open a chat by its id, and nothing runs. The other two take content
  from any app on the device, and from `adb`: the share target
  (`ShareReceiverActivity`) and the external-automation receiver
  (`ExternalAutomationReceiver`), both below. The Quick Settings tile and the
  AppFunctions service are exported too, but only the system can bind them. A
  build-time test holds this list to the manifests, so a new export fails the
  build until it is added — and, if it asks for no permission, named here.
- **One function is published to other apps.** `KnotworkAppFunctionService`
  publishes `search`, a read-only Wikipedia lookup through the built-in
  `search_tool`, on Android 16 and later. Only the system binds the service, and
  only an agent holding `EXECUTE_APP_FUNCTIONS` — which Android 16 grants to
  privileged system apps — can call it. The call does not pass through the
  agent's tool catalogue, so the tool checks both of its switches itself:
  switching `search_tool` off on the Tools screen stops it, and so does *Block
  network from local model*, for every caller.
- **The share target is reachable without the share sheet.** It has to be
  exported for the share sheet to start it on the sending app's behalf, so an app
  can also start it directly and put text of its choosing where the user's own
  message goes — a stronger position than the tool-content injection accepted
  below. What bounds it:
  - it is inert until you bind a share pipeline, and the run is visible: the app
    opens into the chat the run is in, and Android generally lets only an app you
    are looking at start it;
  - **at most 30 shares an hour start a run.** It is one budget for every sender,
    because the sender is not known — so an app that uses it up holds your own
    shares back until the hour moves. A refused share stores nothing and says why;
  - a shared image passes the same pre-flight as a composer attachment, and only
    another app's `content://` address is read;
  - the run is an ordinary chat run, so the approval policy applies unchanged.

  It has no switch of its own (the binding is the switch), no journal, and no
  sender identity. Bind a pipeline you are comfortable running on text you did
  not write.
- **The external-automation contract is off by default and cannot be opened by
  accident.** Any app can broadcast to it without a permission, and a broadcast
  needs no screen: a request can arrive from an app in the background and run
  with nothing shown. So it carries more than the shared defaults above:
  - The switch raises a **consent dialog** naming what is being agreed to, and
    only moves once the user confirms. Turning it back off is immediate.
  - Even switched on it stays **inert until bound** to exactly one pipeline, and
    that binding is an **allowlist, not a fallback**: a request naming any other
    pipeline is refused, never redirected to the bound one.
  - **The sender is not attested, and the app does not pretend otherwise.**
    Android reports a broadcast's sender only when the *sender* opts in, which
    automation apps and `adb` do not. So the callback address a request supplies
    is an unverified claim — shown as such in the journal — and the trust
    decision rests entirely on the user's switch and their binding. This is why
    the callback payload is deliberately thin (the caller's own correlation id, a
    status, and a reason where there is one) and **never carries what the run
    produced**: an unauthenticated address must not be able to ask this app to
    read anything back to it.
  - **Accepted requests are rate-limited** per hour, and **every request is
    journalled** — admitted or refused, with its typed reason — so a profile that
    silently does nothing can be diagnosed, and a looping one is visible.
  - **While it is off, nothing is sent back.** A request is still journalled,
    whatever it says, but no callback leaves the app: not the refusal, and not the
    final report of a run admitted before the switch was turned off. Otherwise any
    app could make this one broadcast an action and a string of its choosing, from
    this app's identity, to a package of its choosing — with the feature off.
  - **Caller text is bounded.** The request id is at most 128 characters and the
    callback's action and package at most 256; a longer value is refused, not cut.
    The journal keeps at most 256 characters of any value a refused request
    carried, so a loop of refusals cannot fill the database.
  - The receiver declares `intentMatchingFlags="enforceIntentFilter"`, which
    **Android 16 and above enforce** and Android 14–15 ignore. The gap is
    narrower than it looks, and deliberately so: that flag is not what validates
    the action. The receiver copies the action verbatim and the use case refuses
    anything the contract does not define, journalling the refusal — so an
    explicit intent carrying a foreign action is refused identically on 14 as on
    16. Every other defence above lives in app code and is unaffected by the
    platform version.
- **No new execution path, no relaxed gate.** A fired trigger, a tile tap or an
  admitted external request runs through the **exact same background path** as a
  scheduled task — the same persisted-run lifecycle, the same foreground-service
  promotion, and the same engine — attributed with a distinct run origin
  (`TRIGGER` / `QUICK_TILE` / `EXTERNAL`) only for accounting. A share runs as an
  ordinary chat run (`SHARE`), in the foreground, since the app opens into it. **An external call asks for a run; it does not approve what the run
  then wants to do.** Crucially, the
  **human-in-the-loop gate stays fully in force**: a tool call the approval
  policy would stop in a chat stops these unattended runs too, and the run
  **parks** on a persistent approval notification and waits — it does **not**
  auto-approve because no UI is attached. Under the default policy that is every
  `SENSITIVE` or `DESTRUCTIVE` call, so an unattended automation can *propose* a
  sensitive action but never *execute* one unreviewed. Setting *Approve tool
  calls* to *Never* lets `SENSITIVE` calls through here exactly as in a chat;
  a `DESTRUCTIVE` call asks under every policy, and the setting is the user's —
  no caller can choose it. An unanswered park is failed once the approval
  window elapses (see *Run-history retention* above and *Two-phase HITL* in
  [docs/architecture.md](docs/architecture.md)). An answer
  settles only the request it was given for — the card and each notification
  carry that request's identity — so a second run waiting in the same chat
  cannot be approved by the answer meant for the first. **A locked phone
  neither shows the call nor approves it**: the notification's Approve asks
  for the device to be unlocked before it is sent (Deny does not — refusing
  authorises nothing), and where Android hides sensitive content the approval,
  question and result notifications show their title only. A lock screen set
  to show all content still shows the text; the setting is the user's. The
  background-execution arc — trigger fires → background run → notification →
  result in the bound chat, including the park-and-approve path — is covered
  end-to-end by an integration test.
- **An unattended run is bounded, and the bound survives being answered.** A run
  started without anyone watching can loop, and with a cloud provider configured
  a loop spends the user's own API key. Two ceilings — a number of steps and a
  number of tokens — are counted on the **root run record** across the whole run
  tree, so a nested sub-pipeline cannot start a fresh allowance and, crucially,
  neither can a resume: answering a background approval hours later continues the
  same budget instead of restarting it. Background runs get their own, tighter
  token ceiling than interactive ones. Breaching a ceiling ends the run with a
  typed reason the surfaces render in plain language; it is a **defensive stop**,
  reported as such, not a silent truncation. A separate stuck-detector ends a run
  that is repeating work without progressing.
- **The journals can be exported, by you, over no network.** Both the trigger
  journal and the external-request journal can be written to a file through the
  system share sheet on an explicit action. There is no network on that path —
  a build-time architecture check fails the build if a network dependency
  reaches the export code. The file carries the journal rows — including a
  failed run's error message, which can quote the failing call — and never a
  run's prompt or answer. Once the share sheet hands the file to
  another app, that app's handling is outside this threat model.
- **A run's trace can be exported, by you, over no network — and it carries the
  prompts.** *Export trace* in the console writes one finished run to the share
  sheet or a picked file on an explicit action; a separate architecture check
  keeps network clients off that path. Unlike the journals, the file holds every
  full prompt the on-device model read (memory excerpts and chat history
  included) and every answer, so it is as sensitive as the conversation. The
  hashes and the run digest in it show that a repeat matches the record; they
  are not a signature and prove nothing about who produced the run. *Verify*
  repeats only recorded on-device model calls and never runs a tool — an
  architecture check refuses any dependency that could reach one.
- **Each trigger owns one bound chat.** A trigger's runs land in a single chat
  session named after it (recurring fires accumulate there), so the results of an
  autonomous run are visible and auditable in the same encrypted store as the
  rest of the conversation — never hidden.

### Imported pipelines and the browser editor

A pipeline file — imported into the app, or opened in the browser editor to
look at it first — is content the user did not write. The importer
(`PipelineJsonSerializer`) bounds what it can make the app store or show:

- **What the editors show is what runs.** A file carries each node's settings
  twice; the run reads the flat copy, and both editors display that copy rather
  than the editor-only one. A router's branches are its outgoing edge labels,
  and the canvas draws a port for each.
- **Unclear or unsafe values refuse the file** instead of being guessed: an id
  that is not one line of at most 128 characters, two nodes or edges sharing an
  id, an edge label that names no branch of its node, an *Input data* switch
  that is neither on nor off, a provider name the app does not know. Names and
  labels become one bounded line; a file over 8 MB is not read.

The browser editor is a second parser of the same format, and a file is often
inspected there before it is imported. It reads a file by the app's rules — the
same config keys, *Input data* flags, provider ids and branch labels — and a
build-time guard (`BrowserEditorImportParityGuard`) checks each rule against the
app's source. It is a single local page with its scripts inline, and it makes no
network requests.

### Local usage statistics (on-device only)

The optional **Usage statistics** screen records coarse counts of how the app is
used — runs per pipeline, run outcomes, trigger firings by kind, and active
days. **Nothing on this path ever leaves the device:** the counters live in the
same SQLCipher-encrypted database as the rest of the user's data, the figures
are deliberately coarse (a firing *kind*, never a schedule time or a Wi-Fi-only
flag), and a **build-time architecture guard** forbids any network import on the
telemetry surface so a regression cannot quietly add an upload. Recording is a
local-only opt-in the user can disable or clear at any time; the *Share as text*
/ *Export JSON* actions are voluntary, one-shot, and routed only to a
destination the user picks (a share sheet or a file). This is **separate from
crash reporting** below, the only telemetry the app can send, and only after an
explicit opt-in.

### Message attachments — images and audio (on-device guarantee)

A chat message can now carry **multimodal** input: one image attachment
(gallery / screenshot / camera) and a voice clip that is transcribed before a
run starts. Both are the most sensitive content a user can hand the agent, so
their handling is constrained more tightly than text — and the constraints are
**structural**, not advisory.

- **Processed strictly on-device.** Image understanding and audio transcription
  run only through the on-device LiteRT-LM engine. No attachment, and nothing
  derived from one, is transmitted off-device as part of normal operation.
- **Attachments never reach a cloud node (release guarantee).** This is the
  central invariant of the multimodal feature: an image is delivered to **at
  most one on-device `LITE_RT` node** and `CloudLlmNodeExecutor` *structurally*
  ignores the image-delivery channel, so no code path can hand an attachment to
  a cloud provider. A pre-flight check (`CheckImageAttachmentUseCase`) runs
  **before** the run is enqueued — for an image attached in the chat and for one
  shared into the app alike — and blocks it whenever the bound pipeline would
  start on a cloud step or has no on-device step that could read it. The chat
  keeps the draft and attachment; a blocked share stores nothing, starts no run
  and says why. Audio never travels the graph at all (see below). The honest framing: this is a guarantee of the **current
  release**, enforced by the delivery code and the pre-flight gate, not a
  property the user has to configure.
- **Image storage is FBE-protected, not SQLCipher-encrypted.** The picked or
  captured image is decoded, EXIF-rotated, downscaled (aspect ratio preserved,
  longest side ≤ 1536 px) and re-encoded to JPEG into the app-private
  `files/attachments/` directory; the **original is never copied in**. A photo
  taken with the camera passes through the app cache first: the camera app
  writes the full-resolution original — EXIF metadata, GPS included — to a
  temporary capture file, which the app deletes as soon as the downscaled copy
  exists, or when the capture is cancelled. That
  directory has the **same weaker-than-the-database at-rest posture as the agent
  workspace** (*Agent file workspace*, above): it is covered by the device's
  **file-based encryption (FBE)** and the app sandbox, but **not** additionally
  wrapped with the app's SQLCipher key. The same asymmetry caveat applies — an
  attacker who can already read app-private storage on an unlocked,
  post-authentication device is out of scope (see *Out of scope*), but the
  difference is called out here so it is not a surprise.
- **A shared image is read only from another app's content.** The share target
  accepts an image from any app, and the app reads it with its own identity. It
  therefore opens only a `content://` URI that another app's provider serves: a
  `file://` path, or a URI of Knotwork's own file provider, is refused without
  being read, so a share cannot pull the app's private files into a chat.
- **Image retention and cleanup.** A stored image is deleted together with its
  owning message and session. Independently, a daily
  `AttachmentOrphanCleanupWorker` (the same charging + idle maintenance window
  as run retention) reclaims any attachment file that no message references,
  with a **24-hour grace window** so a freshly-picked image that is still in the
  composer is never swept out from under the user. The same pass removes every
  temporary handoff file in the app cache that is more than an hour old — a
  camera capture whose result never came back, a voice clip left by a crash,
  share copies and journal exports. Stored images are **not** in Android backup
  or device transfer (see *Backup and device transfer*), and **Erase data** on
  the recovery screen deletes all of them with the temporary copies.
- **Audio clips are ephemeral and deleted after transcription.** A recorded or
  picked clip is written as a temporary file in the app cache
  (`cacheDir/audio/`, FBE + sandbox, and subject to OS cache eviction). It is
  transcribed to text **before any pipeline runs**, and the clip is **deleted as
  soon as transcription succeeds** — only the resulting text survives, as an
  ordinary editable message the user reviews and sends. The audio bytes
  therefore never enter the pipeline graph, are never persisted in the database,
  and never leave the device.
- **Capability flags do not weaken the privacy boundary.** Because the LiteRT
  runtime exposes no capability probe, vision and audio support are **manual
  per-model toggles** (*Image support* / *Audio support* on the Models screen,
  both off by default). They gate whether the agent *attempts* multimodal
  inference; they have **no bearing** on the cloud-exclusion guarantee, which is
  enforced separately and unconditionally.

### Hugging Face access token

Model discovery can browse the curated `litert-community` organisation and
install a chosen file. A user-supplied **Hugging Face access token** (needed
only for gated repositories) is handled exactly like a cloud-provider key:

- Stored exclusively in the **Keystore-backed encrypted store** (AES-256-GCM
  under a dedicated Android Keystore key) — never in plain DataStore, log files,
  exported chat archives, or anything committed to the repository, and in a
  backup only when you tick *Include API keys and sign-ins* (see *Backup and
  device transfer*). An earlier
  development build kept it in plain DataStore; a **one-time migration moves any
  legacy value into the Keystore store and removes the plaintext entry**.
- **Sent only to `huggingface.co`, over HTTPS, on a model-file download.** The
  download code attaches it from the request's own address, so a link the user
  pastes, a mirror, or the CDN a Hub download redirects to never receives it.
  Browsing and metadata calls are public and carry **no token**.

### Downloaded model files

A model file downloaded from Hugging Face is checked before it becomes a model.

- **The hash comes from Hugging Face's own answer.** Its reply to the download
  names the file's SHA-256 (for a file stored in LFS, as model files usually
  are). The
  app reads it only from a request to `https://huggingface.co` and only from the
  hops Hugging Face itself answered — never from the CDN the download is
  redirected to, which is what the hash is checked against, and never from
  another host.
- **The file is hashed before it reaches its final name.** A file whose hash
  differs is deleted and never added to the model list. A notification says the
  file did not match (if the app may post notifications), and so does the Models
  screen the next time it is opened while no other download runs — or setup's
  Download step, or the model's page in Discover, if one of those comes first. A transfer corrupted on the way, or a resume that joined two versions
  of a file, ends here.
- **The Models screen says which files were checked.** A model reads
  **Verified** only while its file's current SHA-256 equals the one Hugging Face
  published at a download that matched; the app knows a file's hash only while
  the file keeps the size and modification time it was read at. Anything else reads
  **Not verified** — a file from a source that names no hash (another host, a
  file outside LFS), a model installed before this check existed, a file the app
  found on its storage with no download behind it, or a file whose content
  changed after its check.
- **What it does not cover.** The check proves the file is the one Hugging Face
  publishes under that name, not that the publisher can be trusted: a repository
  that publishes a harmful file publishes its hash too.

### API keys for cloud providers

- Keys for optional cloud LLM providers (OpenAI, Anthropic, Google, DeepSeek,
  OpenRouter, Groq, and an OpenAI-compatible server you run, if it uses one) —
  and the addresses of servers you run — are stored exclusively in the same kind
  of Keystore-backed encrypted store as the database passphrase (AES-256-GCM
  under its own dedicated Android Keystore key).
- A server you run may need no key. Then no `Authorization` header is sent at
  all, rather than an empty one.
- Keys are never written to plain `SharedPreferences`, DataStore, log files,
  exported chat archives, or any artifact checked into the repository. A backup
  carries them only when you tick *Include API keys and sign-ins*, sealed under
  the backup's password (see *Backup and device transfer*).
- A provider error can quote the failing request, key included (Google
  authenticates by query parameter). Such text is scrubbed before it becomes a
  run's error, a console line or a crash report, so it cannot reach an export,
  the clipboard or Crashlytics that way either.

### MCP server credentials

- Credentials for a configured MCP server (a Bearer token, Basic password, or
  API-key value) **and its custom headers** are stored in the **same
  Keystore-backed encrypted store**, keyed per server by a hash of its URL.
  Headers are stored whole: the form invites an `Authorization` row, so any
  value in it may be a credential.
- The plain `mcp_servers_json` DataStore entry holds only **non-secret**
  metadata (URL, transport, display name) — never the auth payload or a
  header. Earlier builds kept auth, and later custom headers, inline in that
  entry; a **one-time migration moves them into the encrypted store and strips
  them from the JSON**. The encrypted copy is committed before the plain one is
  removed, so an interrupted migration leaves both, never neither.

### Entering a secret

Every field that takes a credential — a cloud provider's API key, the Hugging
Face token, an MCP server's Bearer token, Basic password and API-key value, and
a custom header's value — tells the keyboard it is a password, so a keyboard
that honours the input type neither suggests it nor adds it to its dictionary.
The MCP fields mask what is typed as well. What this cannot stop is a keyboard
that ignores the input type: a keyboard sees everything typed into any field,
which is why an input method granted by the user is outside this policy's scope.

### On-device processing by default

- All inference performed through the on-device LiteRT-LM engine is local.
  No prompt, model output, memory chunk, tool input, or tool output leaves
  the device as part of normal operation.
- The app reaches the network for these actions, and no others. All but the
  last are user-initiated; the last one is not, and is listed as such:
  - Sending a request to a cloud LLM provider that the user has configured
    with their own API key — a `CLOUD` node, the structured-output path, the
    `delegate_task` tool, or a **memory embedding** when the user has selected
    a network embedding provider (OpenAI or Ollama) instead of the on-device
    default.
  - Connecting to an **MCP server** the user added, to list its tools and to
    invoke them.
  - Browsing or searching the curated `litert-community` organisation on the
    Hugging Face Hub from the **Discover** screen, and downloading a model
    file the user selects there or supplies by URL. Browsing is read-only and
    anonymous; only a download from `huggingface.co` itself carries the user's
    token.
  - The `http_request` tool reaching a host the user has explicitly added
    to the **allowed-domains allowlist** (empty by default; see *Outbound
    HTTP and the exfiltration chain* below).
  - Anonymous crash reporting **after** the user has opted in (see below).
  - The built-in `search_tool` reaching `https://<language>.wikipedia.org` with
    a model-composed search term. **This one is on by default** — the pipeline
    seeded on first launch calls it for questions its router judges factual —
    and being classified `READ_ONLY` it passes no confirmation. Its controls
    are the tool's own switch on the **Tools** screen and the *Block network
    from local model* restriction, which withholds it; it has no allowlist and
    no per-call gate. See [PRIVACY.md § 3.4](PRIVACY.md#34-outbound-requests-from-tools).
- A library can open a path of its own. The on-device embedding library
  (MediaPipe) attaches a usage logger to every task it creates, which would
  send usage counts and the device's model, build fingerprint, country and
  carrier to Google. In release builds that call is removed when the app is
  minified, and every release build checks its packaged code for it; the
  `foss` build also lacks the component that would upload it. A `full` debug
  build — made from the source for development, never published — is not
  minified and keeps the call.

### What the agent can reach, and how to check

An agent that can act on your phone is a fair thing to be wary of. This
section says what this one can reach, and how to check it without reading the
code.

The app asks Android for no access to your contacts, messages, call log,
calendar, photos or files, and it is not an accessibility service, so it cannot
read or operate other apps' screens. The permissions it does hold are listed,
with the reason for each, in
[PRIVACY.md § 5](PRIVACY.md#5-permissions-and-why-they-are-requested); the build
fails if one is added and nobody records it. The agent's file tools work
inside one folder of the app's private storage. There is no shell, and the model
cannot write a program and run it.

The model calls a tool only from a Tool or Skill step of a pipeline. Nine of the
fifteen pipelines that ship with the app have neither, so they cannot call
anything. The pipeline a fresh install starts with does call tools: it looks
topics up on Wikipedia, and one of its steps lets the model pick any tool you
have switched on. By default sensitive and destructive calls stop and ask you
first, and a destructive one asks under every setting of **Approve tool calls**;
see [Risk levels and human-in-the-loop](docs/user-guide.md#risk-levels-and-human-in-the-loop).

Every way data can leave the phone is listed in
[PRIVACY.md § 3](PRIVACY.md#3-what-can-leave-your-device). The build fails when
code that can open a network connection does not name the part of that list it
falls under. In the app, the footer of the **More** tab says when the app last
opened a connection; crash reports are sent by their own library and do not
show there.

#### Checking the traffic yourself

[PCAPdroid](https://github.com/emanuele-f/PCAPdroid) shows which app connects
where. It needs no root: it runs as a VPN on the phone itself. Start it before
you open Knotwork, then use the app as usual. With crash reports off, the
maintainer's own capture showed connections to Wikipedia when a pipeline looked
something up and to Hugging Face when a model was downloaded, and nothing else.
Browsing models on the **Discover** screen also reaches Hugging Face. A cloud
model, an MCP server or an `http_request` host shows up only once you have set
it up, and crash reports, if you turn them on in the `full` build, go to
Firebase. A connection anywhere else is a bug; please report it as described in
[Reporting a Vulnerability](#reporting-a-vulnerability).

#### A separate profile

If you want Android itself to keep the app apart from the rest of the phone,
install it in a work profile, for example with
[Shelter](https://f-droid.org/en/packages/net.typeblog.shelter/), or in
[Private Space](https://developer.android.com/about/versions/15/features#private-space)
on Android 15 and later. An app in another profile has its own storage and its
own VPN, and turning the profile off stops it. So PCAPdroid has to run in the
same profile to see the app's traffic, and the model has to be downloaded again
inside it. In October 2026 the maintainer tested the app in a work profile made
with Shelter: it installs, starts and answers with a model downloaded inside the
profile, and turning the profile off stops it. Private Space has not been tested.

#### Seeing what a run did

The console keeps a record of every step of a run — what the model was given and
what it answered — and exports it as one JSON file. On the phone that made the
run, **Verify** repeats its on-device model calls from their recorded prompts
and compares the answers byte for byte, without running tools again. That is
promised on CPU, and on GPU at the same context window; it is not promised on
another phone, and nothing is signed. See [The run
header](docs/user-guide.md#the-run-header-seed-verify-run-again-export).

What none of this covers is listed under [Out of scope](#out-of-scope).

### Prompt injection via tool content (accepted risk)

Content returned by tools is **untrusted model input**, and the agent does
not attempt to sanitize it. This is a deliberate, accepted trade-off — not an
oversight — and it works as follows:

- Text returned by any tool — Wikipedia extracts from the built-in
  `search_tool`, results from user-configured **MCP servers**, the body of an
  `http_request` response, and **the contents of a file the agent reads from
  its workspace** (and the file **names** a listing returns: an imported file
  keeps the name the source app gave it) — is fed back into the context of
  subsequent pipeline nodes. A file the user imported through the Files screen
  (or that an earlier `write_file` produced from untrusted material) is therefore
  **untrusted model input**, exactly like a network tool result: it may
  contain text that reads as instructions to the model. That content reaches
  planning and routing nodes (`DECOMPOSITION`, `INTENT_ROUTER`), so a crafted
  tool result or file can steer which branch a pipeline takes and
  **influence the arguments of later tool calls** in the same run. It also
  outlives the run, within the chat it arrived in: tool results are part of
  that chat's history, which later turns replay to their nodes, and of the
  summary *Compress long chat history* folds that history into.
- Three more sources reach the model the same way without being tool results,
  and are untrusted in the same sense: text **shared into the app from another
  app**, which becomes the run's prompt (the *Original Task*) and is recorded
  as the user's own message; an MCP server's **tool catalogue** — names and
  descriptions, rendered into `$TOOLS` on every run whether or not the server
  is called; and an **imported memory file**, whose text reaches every node
  that reads long-term memory. An import never pins a chunk and never dates
  one later than the import itself — a pinned chunk skips the relevance
  threshold and compaction, and a future date would keep a chunk first in
  `$MEMORY_SUMMARY` — and the import dialog says how many pins the file
  carried.
- An **imported chat** is untrusted the same way: its messages become the
  chat's history, which later turns replay to their nodes. The file decides
  each message's role and date, so the import keeps only user and assistant
  turns (a file's system rows would pass for the app's own notices), dates
  none later than the import, marks every message imported, and writes the
  whole file in one transaction or nothing.
- **Tool output does not reach long-term memory through auto-extract.** The
  extraction pass reads the user's messages and the assistant's replies only —
  never a tool result, a refusal note, a run-outcome line or a message
  imported from a chat file. A reply no model wrote is not read either: an
  Output node in echo mode saves the text it was handed as the reply, so behind
  a Tool node that is the tool's result verbatim. The engine records whether a
  model wrote the text a run carries (a tool's result and the user's prompt
  count as not, pass-through nodes keep what they received), and marks such a
  reply relayed. The transcripts
  and lists the app assembles for a model — the extraction and history
  compression transcripts, the user's message the model is asked about
  before an extraction, a node's chat history, memory and tool-result
  lists, and the memory and tool lists a system prompt or a tool choice is
  given (`$MEMORY_SUMMARY`, `$TOOLS`, a TOOL or SKILL node's catalogue) —
  indent each continuation line of an entry, so an entry cannot open a line of
  its own: a tool result there cannot write a line that reads as a user turn,
  another entry, or a context-block header, and neither can a memory chunk or
  a server's tool description. The payload a node acts on (*Previous Node
  Output*, often a raw tool result) and the *Original Task* are passed as
  written, except that a tool's result is cut to the single-read budget for a
  node on the on-device model.
  What remains: the assistant's replies are read, and a reply can repeat what a
  tool returned, so an injection that gets the model to restate it in its
  answer can still reach the extractor, whose prompt tells the model to ignore
  the assistant's own statements. One other path puts untrusted text into
  memory by design: text the user did not type is read as the user's message —
  shared text, a `schedule_task` instruction the model composed (`SENSITIVE`,
  and the approval card shows it), and an external-automation request.
  `delegate_task` no longer writes the cloud model's answer to memory; it
  returns the answer to the step that called it, like any other tool result.
  A fact that reaches memory can also **replace** a stored one: when it lands
  close to an unpinned entry and the on-device model judges it an update, the
  entry takes the new text and keeps the old one in its history. So an injected
  fact can hide a stored fact from recall, not only add one. The old text stays
  on the device, on the Memory screen; a pinned entry is never replaced, so
  pinning is the way to hold a fact against this; and both facts go through
  `ChatTranscript`, so neither can open a line in the judge's prompt.
- **AppFunctions exposed by other installed apps are not on that list**, and
  the omission is deliberate rather than an oversight. Calling another app's
  AppFunction needs `EXECUTE_APP_FUNCTIONS`, which Android 16 grants to
  privileged system apps only, so an ordinary install never reaches that path
  and no untrusted input arrives through it. The reverse direction is open —
  publishing AppFunctions is available to any app, this one included, so the
  functions it publishes are an inbound entry surface rather than a source of
  tool content; they are covered by *Automation triggers and entry surfaces*
  above.
- The backstop is the **human-in-the-loop gate**: before a `SENSITIVE` or
  `DESTRUCTIVE` tool executes, the chat surfaces a confirmation card showing
  the **tool name and the exact arguments** the model produced, and the run
  suspends until the user approves or denies. The arguments are laid out one
  per line but otherwise shown as the call receives them — no escape, number
  or key rewritten, and text that is not JSON shown as it came — and a
  character that would not show (a direction override, a zero-width space)
  appears as its `\uXXXX` escape, so an argument cannot reorder or hide part
  of itself. Above the call the card shows
  the request the run was started with, labelled by where it came from — the
  user's message, shared text, a trigger's prompt, another app's request, or
  an instruction the agent scheduled, which is never labelled as the user's —
  so a call that does not match what was asked can be seen as such. That text
  is shown as one plain line: no markup, no links, line breaks and
  direction-override characters flattened. An injected instruction can
  therefore *propose* a harmful call, but cannot *execute* it unreviewed. That
  holds under the default approval policy. Setting *Approve tool calls* to
  *Never* removes the card for `SENSITIVE` tools — writing a workspace file,
  delegating to a cloud model, an `http_request` `GET` — so under it an
  injection can make those run unreviewed; a `DESTRUCTIVE` tool asks under
  every policy.
- `READ_ONLY` tools are **not gated by design** — prompting on every lookup
  would make the agent unusable. The residual exposure is that injected
  content can shape further read-only queries and the text of the final
  answer.
- Tools without a known risk level (all MCP-provided tools included) default
  to `SENSITIVE`, the conservative fallback, so they hit the gate unless
  *Approve tool calls* is set to *Never*.
- **An MCP tool cannot borrow another tool's name, or another server's
  decision.** A server tool with the name of a built-in tool or a discovered
  AppFunction is not offered to the agent at all — the call by that name runs
  the device tool, under the device tool's risk. When two servers publish the
  same name, only the first in the user's order that has it switched on serves
  it: the catalogue entry, the per-server risk decision and the call all come
  from that server, and a call that fails there is not retried on another. The
  risk is re-checked against the serving server just before the call, which is
  refused if a reconnect handed the name to a server with a different decision
  after the gate asked. An approval recorded on a run that waited in the
  background applies only to the call it was given for — the same arguments at
  the same risk; if the resumed run resolves differently, the user is asked
  again. The Tools screen marks a server tool that is not offered.

**Recommendation:** when connecting an MCP server you do not fully trust —
or one that serves content from the open web — set the tool-approval policy
in **Settings → Restrictions** to require approval for **every** tool call,
regardless of risk level. That closes the ungated read-only path for the
price of one extra tap per call.

### Outbound HTTP and the exfiltration chain

The file tools and the `http_request` tool together create a concrete
**data-exfiltration** shape that did not exist when the agent could only read
the web and talk to a local model: an injected instruction (planted in a file
the agent reads, or in any tool result — see above) tells the model to
`read_file` something private and then `http_request` it to an
attacker-controlled URL. `http_request` is the most security-sensitive tool in
the workspace set and is designed conservatively around exactly this chain.
The defences are layered so that no single one has to be perfect:

- **Empty allowlist by default, tool hidden until opt-in.** `http_request`
  can only reach a host the user has explicitly added to the allowed-domains
  list (Settings → Tools → Allowed domains, persisted in DataStore). While the
  list is empty the tool is **not published to the agent at all** — it never
  appears in the tool catalogue — and a direct invocation is refused. There is
  no default destination an injection could reach.
- **Exact-host matching, no implied sub-domains.** Matching is exact and
  case-insensitive: adding `example.com` does not authorise `api.example.com`.
  An injection cannot widen the user's grant by guessing a neighbouring host.
- **Human-in-the-loop, by method.** Risk is resolved per request through
  `HttpRequestPolicy`: a `GET` is `SENSITIVE` and a `POST`/`PUT`/`DELETE` is
  `DESTRUCTIVE`. A `POST`/`PUT`/`DELETE` passes the HITL gate under every
  approval policy; a `GET` passes it unless *Approve tool calls* is set to
  *Never*, which leaves a `GET` — a request that can still carry data out in
  its query string — with the allowlist as its only control. The confirmation
  card shows the model-produced **URL and arguments**, so a user who is paying
  attention sees the destination before the data leaves the device. An
  unparsable call falls back to the strictest risk.
- **Stored-credential filter.** Before a request is sent, its URL, header
  names and values, and body are scanned for every saved cloud-provider API key
  — whichever providers are set up, the list follows the providers the app
  supports rather than being written out by hand — the URL and the body also
  percent-decoded. A request carrying one as written is refused outright, even
  with user approval. It is a substring filter, and it promises what one can:
  a key the model splits across fields or encodes some other way is not
  recognised, so a key the model has seen is protected by the gate and the
  allowlist, not by this filter alone.
- **Headers the transport owns are refused.** `Host`, `Content-Length`,
  `Transfer-Encoding`, `Connection` and their kind are set from the URL and the
  body, never from the model's arguments: a `Host` header would choose the
  virtual host behind an allowlisted address, which the allowlist never saw.
- **Every call has a deadline and ends with the run.** One hop may take at
  most 60 seconds from connecting to the last byte of the body, and stopping
  the run cancels a call in flight — a response that keeps trickling can no
  longer hold the run, *Stop*, or the chats queued behind it.
- **Redirect re-validation.** Automatic redirects are disabled; each hop is
  re-validated against the same allowlist (a redirect that points outside it
  aborts the request), the chain is capped, and credential headers are
  stripped when a redirect crosses to a different host. A redirect cannot be
  used to slip past the allowlist.
- **Transport floor.** Public hosts must use `https`; cleartext `http` is
  permitted only for loopback / private addresses written as literals — plain
  decimal IPv4, or IPv6 `::1`, `fc00::/7` and the Yggdrasil range `200::/7` (the
  same rule the app applies to a local Ollama or MCP server;
  the platform network-security config permits cleartext app-wide, because it
  cannot express "any private address"). The shared client that model
  downloads and discovery use enforces the same floor on **every hop**,
  including redirects it follows itself — and so does the transport of every
  model client (chat, structured output, `delegate_task`, memory embeddings):
  each hop, redirects included, must be https, or an approved private address,
  and while *Block network from local model* is on, this device or a private
  address. A model server that answers with a redirect elsewhere does not take
  the prompt with it.

The residual risk is the honest one: a user who has **deliberately added a
host to the allowlist** and then **approves** a `SENSITIVE`/`DESTRUCTIVE`
`http_request` to it — or has set *Approve tool calls* to *Never*, so a `GET`
needs no approval — can still send workspace data to that host — the tool is
doing exactly what the user authorised. The allowlist and the HITL gate make
that an explicit, reviewable decision rather than a silent capability, which
is the design goal; they do not (and cannot) override a user who chooses to
trust a destination. The Files screen warns about this when adding a domain.

### Build and release integrity

Published APKs are built and signed by the release workflow, in the same job
that decodes the signing key. What that job executes is pinned: every GitHub
Action by commit SHA, the Gradle distribution by checksum, and every dependency
by its publisher's signing key or, where there is no signature, by checksum
(`gradle/verification-metadata.xml`). The build runs on the JDK the workflow
installs rather than one Gradle downloads. A change to what the shipped manifest
declares — a permission, an exported component, a package-visibility entry —
fails the build until someone records it, so a library cannot add one unnoticed.
Every commit under review is scanned for secrets. How each guard works, and what
it does not cover: [`docs/static-analysis.md`](docs/static-analysis.md)
§ *Supply chain*.

### Out of scope

The threat model does not attempt to defend against:

- A device that is rooted, jailbroken, or otherwise compromised at the OS
  level.
- An attacker with physical access to an unlocked device.
- Screen capture, accessibility services, or other apps with elevated
  privileges granted by the user.
- Prompt-injection attacks delivered through content the user feeds into the
  model. The agent confirms destructive or sensitive tool invocations with
  the user (human-in-the-loop), but it cannot prevent the model from
  producing untrusted output. Injection through **tool-returned** content and
  through **files the agent reads** is documented separately above
  (*Prompt injection via tool content*), as is the read-then-exfiltrate chain
  it can drive (*Outbound HTTP and the exfiltration chain*) — same
  conclusion, same backstop: the human-in-the-loop gate and the conservative
  `http_request` allowlist bound what an injection can *do*, not what the
  model can *be told*.
- Vulnerabilities in third-party dependencies. Those should be reported to
  the respective upstream projects.

---

## What Is Collected (Crash Reporting)

Crash reporting is **opt-in and disabled by default** — and entirely absent
from the FOSS build:

- **The `foss` (F-Droid) build has no crash reporting at all.** It ships no
  crash-reporting or analytics SDK, binds a no-op crash reporter that records
  and transmits nothing, and hides the consent toggle. The on-device embedding
  library does bring Google's data-transport libraries into both builds; `foss`
  removes the components that could send anything (see
  [docs/release.md](docs/release.md) § *Known residuals*). The controls below
  apply to the `full` distribution only. See
  [docs/release.md](docs/release.md) § *FOSS / F-Droid build*.
- The `full` flavour's `AndroidManifest.xml` overlay sets both
  `firebase_crashlytics_collection_enabled` and
  `firebase_analytics_collection_enabled` to `false`, which disables Firebase
  auto-collection at process start.
- A runtime gate in `CrashReportingRepository` short-circuits every reporting
  call to a no-op until the user toggles
  **Settings → Privacy → Send anonymous crash reports** to on. The toggle is
  accompanied by an in-app description of what is collected.
- **Debug builds never enable crash reporting.** The opt-in observer that
  forwards events to Firebase is only installed in release builds; debug
  builds use a local Timber tree and do not touch Crashlytics regardless of
  the persisted preference.

When (and only when) a user has explicitly opted in on a release build, the
following information may be transmitted to Firebase Crashlytics:

- Stack traces for fatal crashes and non-fatal `Log.WARN` / `Log.ERROR`
  records captured by Timber. A non-fatal record carries the error's type,
  its stack frames and the fixed text written at the logging call — not the
  error's own message, nor any value the call fills in (a file path, a tool
  argument): those are where user data travels, so they are dropped before
  the record leaves the app.
- Device model and Android OS version.
- App version and build identifier.
- Two custom keys set by the pipeline engine: `active_pipeline_id` and
  `active_model` (the identifier of the pipeline and the model in use when
  the event occurred).
- The random installation identifier Crashlytics creates to count affected
  installations, and the Firebase installation ID it is rotated with. Neither is
  derived from the user or the device hardware; both change on reinstall.

The following are **never** transmitted off-device, even with crash reporting
enabled:

- The contents of chat messages, model prompts, or model replies.
- Long-term memory chunks or any user-authored text.
- Tool inputs, tool outputs, or arguments produced by the agent.
- API keys, passphrases, or any value stored in the Keystore-backed
  encrypted stores. A key quoted inside an error message — Google puts it in
  the request URL — cannot reach a non-fatal record, which carries no error
  message at all.
- Personally identifying information beyond the device/app metadata listed
  above.

Firebase Analytics collection is never enabled, and the Analytics SDK is not
shipped in either flavour: the consent toggle enables Crashlytics alone, and no
analytics events — automatic or custom — are collected. An earlier build did
flip Analytics collection alongside Crashlytics; that call, and the dependency
behind it, are gone.

The user can revoke consent at any time from the same settings entry; the
runtime gate then returns every reporting call to a no-op.

---

## Reporting a Vulnerability

Please report suspected vulnerabilities **privately** through GitHub Security
Advisories, using the **Security** tab of this repository and the
"Report a vulnerability" action. This opens a private channel between you and
the maintainers; public issues should not be used for security reports.

When reporting, please include:

- The affected version (commit SHA or build identifier).
- A clear description of the issue and its security impact.
- Reproduction steps, proof-of-concept code, or sample data, if available.
- Expected versus actual behavior.
- Any suggested mitigation, if you have one.

Response expectations:

- **Acknowledgement:** best effort within 7 days.
- **Fix timeline:** no fixed SLA at the current pre-release stage. We will
  communicate a target timeline with you after triage.
- Please do not publicly disclose the issue until a fix has been released or
  we have agreed on a coordinated disclosure date.

Reports about vulnerabilities in third-party dependencies (LiteRT-LM, Koog,
Room, SQLCipher, Firebase, and so on) should be filed with the respective
upstream projects. We are happy to receive a courtesy heads-up if such an
issue materially affects this project.

---

## Scope

In scope for this policy: source code in this repository, build configuration,
and the runtime behavior of the resulting Android application.

Out of scope: vulnerabilities in third-party dependencies, model-quality
issues (hallucinations, refusals, biased output), and reports that require an
attacker to already control the device or its operating system.
