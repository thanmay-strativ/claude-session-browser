# Claude Session Browser — Development Notes

Everything needed to pick this project up cold: what it is, what it contains, how every
feature works, how to build/install/release it, what broke along the way and why, and the
traps that are specific to this codebase.

Current version: **1.1.19**. Target IDE: **PyCharm 2026.2** (built against IC 2025.2).

> Under git since `4a44699` ("initial commit of Claude Session Browser 1.1.19"), on `main`,
> tagged `v1.1.19`, published at
> <https://github.com/thanmay-strativ/claude-session-browser>. Every release is an annotated
> tag, so `git describe --tags` tells you which build a working tree corresponds to.

---

## 1. What this is

Two components shipped as one plugin:

| Component | Language | Where it lives | Role |
|---|---|---|---|
| IDE plugin | Kotlin 2.1, JVM 21 | `src/main/kotlin/` | Tool window, transcript viewer, stats, resume |
| `claude-session-cache` | Python 3.11+ | `mcp-server/` | SQLite+FTS5 index of every session, exposed to Claude over MCP |

The Python package is **bundled inside the plugin jar** at build time (`bundleMcpServer`
task in `build.gradle.kts`) and extracted to the user's home on first enable, so a shared
zip works on a machine that has never seen this checkout. Sources stay in `mcp-server/` —
one source of truth, copied in at build time.

### On-disk locations (all outside the IDE config)

| What | Path |
|---|---|
| Extracted MCP server | `~/.claude-session-browser/mcp-server` |
| Its venv entry point | `~/.claude-session-browser/mcp-server/.venv/bin/claude-session-cache` |
| Bundle fingerprint | `~/.claude-session-browser/mcp-server/.bundle-version` |
| Cache database | `~/.claude-session-cache/sessions.db` |
| Titles / pins / tags / environments | `~/.claude-session-browser/metadata.json` |
| Scheduled job (indexes, and syncs when configured) | `~/Library/LaunchAgents/com.mahadi.claude-session-cache.plist` |
| Claude transcripts (read-only) | `<configDir>/projects/*/*.jsonl` |

Plain JSON for the metadata is deliberate: both the Kotlin plugin and the Python package
read the same file, so tags set in the UI become searchable dimensions in MCP.

---

## 2. Repo layout

```
build.gradle.kts                 version, IntelliJ platform deps, MCP bundling task
updatePlugins.xml                 custom repository descriptor for in-IDE auto-update (§5)
src/main/resources/META-INF/plugin.xml   description + change-notes (bump with the version)
src/main/kotlin/com/mahadi/claudesessions/
  ui/SessionBrowserPanel.kt      1278  tool window: toolbar, tree, painted row renderer (hover and press feedback), context menu, New session
  ui/StatsView.kt                 664  stats dialog + all chart components
  ui/SessionSettingsDialog.kt     349  environment (account) editor
  ui/DesignSystem.kt              870  validated palette, Card, Chip, ActionChip, OverflowRowLayout, StatTile, bar primitives
  ui/TranscriptView.kt           1065  the conversation tab: header, search, follows the file, drives the chat process
  ui/TranscriptRows.kt            870  every row: message cards (with image thumbnails), one-line tool rows, diffs, permission card
  ui/QuestionCard.kt              334  Claude's multiple-choice questions as a picker: option rows, Other, Send answer, Skip
  ui/ChatInputBar.kt              951  reply box, send/stop and paperclip buttons, the Cmd+V action, the suggested next prompt, the / menu, model/effort/mode pickers, the status line under it, jump-to-latest pill
  ui/ChatAttachmentUi.kt          279  what a clipboard/drop holds (`ClipboardAttachments`), paste/drop handler, wrapping tray layout, attachment chip
  ui/ContextPickerUi.kt           454  the Context popup the paperclip opens: search box, Files/Folders lists, Global, Add All Open Files
  ui/SlashMenuUi.kt               332  the / menu: list panel (rows, keys), its popup above the box
  ProjectFiles.kt                 113  the session folder's files and folders (git's own list, or a walk) and the search over them
  ChatAttachments.kt              151  pasted and picked images/files -> content blocks; shrinking; previews from a transcript
  ChatStatus.kt                   156  wording of the status line, rate-limit cache, `/usage` text reader, remembered context windows
  UsageProbe.kt                    60  runs `claude -p /usage` (no tokens) so 5h and 7d show before the first reply
  SlashCommands.kt                198  the commands behind the / menu: asks a short `claude -p` once per project, ranking, parsing
  ModelNames.kt                    47  claude-sonnet-5-5 -> "Sonnet 5.5", the models the picker offers
  ui/TranscriptText.kt            270  wrapped prose and code panes
  ui/Markdown.kt                  268  Markdown subset to blocks and HTML, bare web addresses as links
  ui/Motion.kt                     48  the few animations, in one place, switchable off for tests
  McpRuntime.kt                   425  extract/install/upgrade the Python server (rebuilds a venv whose Python is gone), launchd agent
  SessionMetadataStore.kt         291  metadata.json read/write, environments, active account
  UsageStatsService.kt            189  per-account usage from transcripts (14-day window)
  SessionResumer.kt               182  opens claude --resume in a terminal tab
  ClaudeSessionScanner.kt         290  transcript -> ClaudeSession list, saved between IDE starts, grown files read on
  ClaudeChatProcess.kt            388  the headless claude process behind the reply box, and the note it gives Claude about having no terminal
  TranscriptTail.kt                78  follows a growing transcript, parsing only whole new lines
  NewSession.kt                    40  a session id and transcript path before the file exists
  AskedQuestions.kt                54  reads an AskUserQuestion request, builds the answer
  ClaudeTranscriptReader.kt       412  one transcript line -> TranscriptEntry list (+ model, mode, context size)
  CacheStatsService.kt            108  reads the Python CLI's JSON stats
  McpRegistrationService.kt       105  claude mcp add/remove, per-account config file
  SessionTags.kt                   80  derived (automatic) tags
  SessionAutoTagger.kt             66  optional AI tag suggestions via claude -p
  JsonAccess.kt                    32  shared null-safe Gson accessors
mcp-server/src/claude_session_cache/
  queries.py                      450  all reads incl. cache_stats, account scoping
  ingest.py                       361  incremental indexing with watermarks
  parser.py                       276  transcript parsing
  server.py                       216  MCP tool definitions
  db.py                           182  schema, migrations, indexes
  metadata.py                      90  reads the shared metadata.json
  cli.py                           73  ingest / search / stats / serve
  redact.py                        52  secret redaction on ingest
```

Total: ~10,300 lines Kotlin (plus ~700 of tests under `src/test`), ~1,700 lines Python.

---

## 3. Features

### 3.1 Session list (tool window, left)

- Scans the **active account's** session directory, groups by project, pins the currently
  open project to the top. Pinned sessions sort above the rest, then newest first.
- **Two-line painted rows** (`SessionRowRenderer`, a hand-painted `TreeCellRenderer`):
  - Line 1: play button · pin dot (if pinned) · title (ellipsised)
  - Line 2: relative time · model · message count · **branch chip** · tag chips. A session
    whose transcript was written to in the last 20 seconds shows a green dot and **Active**
    in place of the relative time.
- **Play button at the row start** resumes the session without opening it. Its hit target
  is the leading 28px strip. See §7 for why it is leading and not trailing. At rest it is a
  muted triangle; the green disc shows on the row under the pointer and the selected row, so
  the one green on the list at rest is an **Active** dot.
- **Spacing does the separating**: session rows are 52px with the two lines centred, project
  rows 36px with the name in bold and its session count in muted text. There is no count pill,
  no rule after a project name and no divider under a row (they turned 20 closed projects into
  a ruled sheet). The **tree paints hover and selection**, not the row: `configureTree` calls
  `TreeHoverListener.DEFAULT.addTo(tree)`, so the IDE's tree look draws both in one shape from
  one left edge. When the row painted its own hover it started at the row's indent, 12px right
  of the tree's selection, so the two never lined up.
- The **branch is never dropped**: it is drawn before tags and shortens
  (`feature/PROJ-1234-new-thing` → `PROJ-1234-new-thing` → ellipsis) rather than
  disappearing. Tags fall off the end instead. Detached `HEAD` is shown, not hidden.
- Row tooltip: first prompt (XML-escaped) + full branch + interaction hint.
- Search matches **title, first prompt, project name, project path, git branch, and all
  tags** (manual + derived). Turn on **All** to also grep message text (slower, threaded,
  generation-counted so stale results are discarded).
- Filters: All / Today / This week / Pinned / Untagged.
- Context menu: open, continue, rename, reset title, edit tags, suggest tags (AI), pin,
  export Markdown, copy id, copy resume command, reveal in Finder, delete (single or
  multi-selection).
- Auto-refresh every 10s (toggleable, `SessionSettings.autoRefreshSeconds()`); stops when the
  panel is not displayable. A refresh keeps the groups you opened, the selected rows and the scroll
  position (JTree scrolls to show a group it opens, which made the list jump), shows no spinner, and
  one that finds the same list only repaints. `ClaudeSessionScanner.shared` serves every window: it
  only re-reads a transcript whose size or modified time changed, reads a grown one on from where the
  last whole line ended (`readBytes`; a file that shrank or changed without growing is read from the
  start), reads files in parallel, and saves its summaries to
  `~/.claude-session-browser/session-summaries-v1.json` at most once a minute. On 717 transcripts
  (1.5 GB) that took the first list from 6.7 s to 2.6 s, and every later IDE start to 16 ms. A custom
  title is applied at read time, so renaming does not need the file.
- **+ New session** (second toolbar row): a menu of this project's folder and the folders
  sessions already exist in, plus Choose folder. It opens an empty conversation tab; the
  session is created by the first message.

### 3.2 Conversation tab (editor tab, on double-click)

The tab is a live conversation. `TranscriptTail` follows the transcript file as it grows (a byte
offset plus a carry for a half-written last line, polled every 450ms while the tab is showing),
so a session running in a terminal appears here as it happens.

- Header: **two short rows** (about 80px). The title (shortened with "…" when narrow), then
  **Files touched** and **Open in Terminal** on the right; under them the metadata chips
  (project, date, message count, model, branch, up to 4 tags, dropped from the right when the
  tab is narrow) and the 260px search box. It was four rows and about 150px, with the right half
  of the header empty.
- **Files touched** is a searchable dropdown (`Files touched (12)`): file name in front,
  directory greyed behind it. Enter/click copies the **full path**; ⌘-click several to copy
  them newline-separated; type to filter.
- Your messages are a tinted card with a blue rail; Claude's replies sit straight on the page
  (`Card(outlined = false)`), so a long session is not a stack of boxes. Each starts with a dot
  in the speaker's colour and the name, "You" (blue) or "Claude" (green), in ink: small text in a
  mid-tone hue misses 4.5:1 contrast on every surface it sits on. A message's Copy shows only
  while the pointer is over it, and keeps its room while hidden so the header does not move.
  Reply text is one size above the label font, with 10px between paragraphs and 14px between
  rows; Swing's HTML ignores `line-height` and paragraph line spacing (checked), so space between
  paragraphs is what opens the text up.
- Everything between two messages, the tool calls and the thinking, is one quiet block with one
  painted line per step (`RowHeader`): a status dot, the tool name, what it was about, and
  "+3 -1" for an edit. A line opens on click to show the full command, a diff for
  Edit/MultiEdit/Write, or the output (first 12 lines, then "Show all"). A row's body is not
  built until it is first opened. A turn that took 5 seconds or more ends with "Worked for 1m 14s".
- Search highlights the matched text inside rows and steps through the matches with Enter.
- The view sticks to the bottom while you are at the bottom. Scroll away and a **Jump to latest**
  pill fades in.

**Replying (`ChatInputBar`, at the bottom of the tab)**

- Enter sends, Shift+Enter is a new line, Up and Down walk earlier prompts. **Stopping a turn** is Ctrl+C
  (`isStopChord`: running, Control only, and off the Mac only when no text is selected, because Ctrl+C is
  Copy there) or Esc. Nothing else stops one: Enter on an empty box does nothing, and the round button only
  ever sends (it is greyed out while Claude works with nothing typed; it had a stop square in 1.4.2 and
  earlier). While a turn runs the hint under the box reads "Ctrl+C to stop", since the button no longer
  says it.
- **What the panel cannot do, and the Artifact tools.** Claude Code loads some tools only for some
  apps, and tells them apart by `CLAUDE_CODE_ENTRYPOINT`. A `claude -p` reports itself as `sdk-cli`, which
  leaves out the Artifact tools (`Artifact`, `ArtifactComments`, `ArtifactData`) and the `claude-artifacts`
  server (`mcp__claude-artifacts__*`); `cli` under `-p` does not add them either. `claude-vscode`, the IDE
  chat panel this plugin works like, does: `ClaudeBinaryLocator.commandLine` sets it for every `claude` the
  plugin starts (chat, `/usage`, the `/` menu). Checked with Claude Code 2.1.339 by diffing the `init`
  event: the only differences were those tools, a few artifact skills (slides, whiteboard, diagrams) and
  `ultrathink`; a real `mcp__claude-artifacts__list_types` call worked, and AskUserQuestion still arrives
  as a `can_use_tool` request. The `claude.ai` connectors that need signing in still show as
  `needs-auth`, since there is no way to run the sign-in here. `PANEL_NOTE` (passed with
  `--append-system-prompt`) tells Claude this, so it answers in one line and points at **Open in
  Terminal** instead of guessing, advising `/mcp`, and retrying. The `init` event is also where to look
  when a tool seems missing: it lists `tools`, `mcp_servers` with a status each, and `terminal_slash_commands`
  (`doctor`, `color`, `focus`, `reload-plugins`). Probing it needs the real binary (`claude` is a shell
  function in some setups), `--no-session-persistence` (or each probe leaves a session in the list), and
  the login in the environment (a bare `env -i` loses it). The set of `claude.ai` connectors in `init`
  changed between runs of the same command, so do not read a conclusion from one run.
- **Claude's questions are a picker.** `AskUserQuestion` arrives as a `can_use_tool` request whose input is
  `{questions: [{question, header, multiSelect, options: [{label, description}]}]}` (1 to 4 questions, 2 to 4
  options each). `AskedQuestions.kt` reads it; `QuestionCard` shows each question with its options as
  rows you click (round marker for one choice, square for several, "Choose any that apply"), an
  **Other** row that opens a text box, **Send answer** (flat and inert until every question has an
  answer, with "N left" when there are several) and **Skip**. The answer goes back as `allow` with
  `updatedInput` = the same input plus `answers`, an object keyed by the question's text whose value is the
  chosen label (several labels joined with ", ", or the typed words). Checked with Claude Code 2.1.340
  against the real CLI: Claude receives "Your questions have been answered: ... = Blue" and carries on;
  allowing without `answers` (what **Skip** does) gives "The user did not answer the questions", and
  Claude says so rather than guessing. The card is a transient row like the permission card, and the
  status line says "Waiting for your answer". Text in it is `ProseText(html, measureSlackPixels = 8)`:
  bold paints a few pixels wider than Swing measures it, so a bold sentence that fitted a line by a
  hair was measured one line short and lost its last line (`measureSlack` in `WrappedTextPane`; plain
  text did not show it, and long all-bold sentences elsewhere could).
  **A `PreToolUse` hook on `AskUserQuestion` gets the question first.** A notch or menu bar app that
  holds that hook (m_notch does, for 300s) shows its own card, and what it answers (or its "Skip", which is
  a `deny`) is the outcome; only when it lets go with no decision (its "Reply in terminal", or the timeout)
  does Claude Code ask the panel. That is why the panel does not wait for the request: the `assistant`
  event carrying the `tool_use` (id and input) comes first, checked with Claude Code 2.1.340 (the request
  that follows names the same `tool_use_id`). `ClaudeChatProcess` reports it as
  `ChatListener.onQuestionAsked`, `TranscriptView.showAskedQuestion` puts a `QuestionCard` on screen at
  once, keyed by the tool call id, and `showQuestion` connects the request to that card with
  `QuestionCard.bind` when it arrives (`PermissionRequest.toolUseId`). Until then Send and Skip are quiet
  and the rows can still be picked; after 1.5s a line says it is waiting for Claude Code and that another
  app showing the question can answer it, or release it with its Reply in terminal. If the question is
  dealt with elsewhere (answered or skipped in the notch) no request ever comes, and the question's
  `tool_result` in the transcript (`dropQuestionCard`), the end of the turn or the process exiting takes
  the card away. A row in the history reads as its question (`AskUserQuestion: Which colour?`), and opened
  it lists the choices. `testAQuestionAnsweredFromThePanelReachesClaude` is off unless
  `CLAUDE_LIVE_QUESTION_TEST=1` is set too: each run pops a card on screen and is answered before the
  panel sees it.
- **The conversation stays on its last row when the reply box grows.** `stickToBottom` was only
  honoured when the messages column was resized, so a taller reply box (a long message, a pasted
  picture) shrank the viewport from below and hid the last rows, such as a question's Send answer button.
  The viewport's own resize now re-sticks too (`stayOnBottom`); `testTheConversationStaysOnItsLastRow...`
  fails by exactly the box's growth (220px) without it. Note for tests: `ComponentEvent`s are not
  delivered by `dispatchAllInvocationEventsInIdeEventQueue`, use `dispatchAllEventsInIdeEventQueue`, and
  lay the view out with `SnapshotSupport.render`, since an unrealised view has a 0 by 0 viewport.
- **Claude in Chrome needs `--chrome` under `-p`.** In a terminal, the Chrome tools (`mcp__claude-in-chrome__*`,
  20 of them) load when the account's `.claude.json` has `"claudeInChromeDefaultEnabled": true`. Under
  `claude -p` that setting is ignored: the `init` event had no Chrome tools and no `claude-in-chrome`
  server, and a chat answered "the Claude in Chrome tools aren't loaded" for a task the terminal could do
  (checked with Claude Code 2.1.340, `claude-vscode` entrypoint, with and without the flag, and with the
  panel's own stream-json flags: 20 tools, server `connected`). `chatArguments` adds `--chrome` when
  `chromeDefaultEnabled` reads that setting as true from `$CLAUDE_CONFIG_DIR/.claude.json` (or
  `~/.claude.json`); a missing key, a missing file or unreadable JSON leaves Chrome off, so someone who
  turned it off in the terminal is not switched on here. Only the chat process gets the flag, not `/usage`
  or the `/` menu. A chat already running keeps the tools it started with; a new one gets them. Every
  Chrome tool call still goes through the permission card.
  Under the box: model, effort and permission-mode pickers (remembered across sessions; "Session
  default" passes no flag). The model picker passes an explicit id such as `claude-sonnet-5-5`, so
  the label and what runs cannot disagree; the list is in `ModelNames.CHOICES` and needs a row when a
  model ships. A saved `opus`/`sonnet`/`haiku` from 1.3.0 is migrated to the listed model.
- **Suggested next prompt.** The chat process starts with `--prompt-suggestions true`; a few seconds
  after a turn's `result`, Claude Code sends `{"type":"prompt_suggestion","suggestion":"..."}` (checked
  against 2.1.337: nothing arrives after a one-message chat, and only that one line follows the last
  `result`, no stream events, so it cannot be mistaken for a new turn). `ChatListener.onPromptSuggestion`
  hands it to `ChatInputBar.setSuggestion`, which shows it as the empty box's grey placeholder with a
  `Tab` hint. Tab or the Right arrow (no modifiers) fills the box with it; typing, sending, a new turn
  starting, or the box being blocked hides it for good. It costs one small extra model call per turn,
  as in Claude Code itself, and only shows for turns this tab ran, since a session driven in a
  terminal never sends its suggestions here.
- **When a turn is running.** `turnsInFlight` is set by a send and set back to zero by a `result`. It is
  not a count of messages: a message sent while a tool runs is merged into that turn and gets no
  `result` of its own (checked with the CLI: two sends, one `result`), so counting sends left the box
  on "working" with a Stop button long after Claude had finished. A queued turn that starts after a
  `result` announces itself with its first status event, which marks the box as running again. Stop
  sets `stopRequested`: the `result` that follows it (`error_during_execution`) is not shown as an
  error, and early copies of sent messages that were never saved are dropped. A saved message
  removes every early copy with the same text, not just one.
- **A message sent while Claude works is saved differently.** Claude Code writes it as an
  `attachment` line of type `queued_command` (`commandMode: "prompt"`), not as a `user` line, when
  it is slipped into the running turn. `ClaudeTranscriptReader.queuedPromptOf` reads it as your
  message; one from a background task (`origin.kind` other than `human`) is left out. Before that,
  the early copy of the message sat at the bottom, under everything Claude did next, until the turn
  ended, and the message was missing from the conversation when the tab was opened again.
- **Working line.** While a turn runs, `ChatInputBar` slides a short accent line (28% of the width,
  2px, one pass every 1.4s at a constant speed) along the top edge of the reply box, painted in
  `paintChildren` so the hairline border does not cover it; only that strip is repainted each
  frame. The small spinner by the clock was easy to miss.
- **Pictures stay inside the conversation.** `ImageThumb` and the attachment chip round their corners
  with `Graphics2D.clip(shape)`, which narrows the clip Swing hands over. Setting it with
  `clip = shape` replaced that clip, so a picture half scrolled out of view was also drawn outside the
  scroll pane, over the reply box.
- **Text colour in code panes.** `CodeText` is a styled document, which paints any run without a colour
  of its own in black whatever the pane's foreground says (invisible in the dark theme, where tool
  output and commands were black on dark grey). The pane's colour is set on the document's default
  style, which every run without its own colour falls back to; highlighted tokens keep theirs.
  `Ui.inkMuted` is the IDE's help-text grey lifted 35% toward the normal text colour, for the same
  reason. The test environment cannot switch to the dark theme, so `CodeTextColourTest` checks the
  default style and the painted pixels with the muted colour instead.
- **The paperclip and the Context picker.** The paperclip (`ContextButton`, painted) opens
  `ContextPicker`, a component popup above it. Typing searches the session's files and folders
  (`ProjectFiles.search`: every word must be in the path, a name that starts with the first word
  first, shorter paths first, at most 100 shown); **Files** and **Folders** browse one kind, Backspace
  on an empty search goes back; **Global Files and Folders** opens the IDE file chooser in the project
  folder; **Add All Open Files** asks the listener (`openFiles()`, the editor's local files without
  the session tab). The list is read once per opening, off the UI thread, with `git ls-files
  --cached --others --exclude-standard` (so ignored folders such as `build` stay out), or a walk
  that skips `.git`, `node_modules`, `build` and the like when there is no git. A folder is attached
  as an `@/abs/folder` reference (`FileReference.isFolder`, its chip shows a folder), the same file twice
  stays one chip. Nothing in the picker animates: it is driven from the keyboard.
- **Attachments.** `AttachmentTransferHandler` wraps the text area's own handler: a copied image
  (see the limitation below for when text beside it counts) or a file list becomes an attachment, anything else
  pastes as before. The same handler on the surface accepts drops. Images are scaled to 1568px on the
  long side and sent as `{"type":"image","source":{"type":"base64",...}}` blocks followed by a text
  block (JPEG when the PNG would be over 3.5 MB; the API limit is 5 MB). Other files are sent as
  `@/abs/path` lines in the text, which Claude reads with its own tools (spaces in the path work).
  Max 10 per message. Claude Code stores the image inline in the user line plus an `isMeta` line
  `[Image: source: ...]`, which the reader skips; the reader keeps a small copy for the card.
- **The status line under the box** mirrors the Claude Code status line. Sources: context used is
  the last turn's usage in the transcript, the window is `result.modelUsage[model].contextWindow`
  (remembered per model, so it shows before the first reply of a session); 5h and 7d come from
  `rate_limit_event.rate_limit_info.unifiedWindows` (fraction used and reset time), which Claude
  Code only sends while answering. For a tab opened to read, `UsageProbe` runs `claude -p /usage
  --no-session-persistence` (same binary and `CLAUDE_CONFIG_DIR` as the chat, no model call, no
  tokens) and `UsageText` reads its two lines (`Current session: 49% used · resets Dec 7 at 2:10pm
  (Asia/Dhaka)`); at most once per ten minutes, started from `ClaudeSessionFileEditor` so the
  headless tests never launch it. The last report is kept in settings and a window whose reset
  time has passed is hidden; tool calls are the `tool_use` blocks in the transcript; "up" is time
  since the first entry. Warning colour from 50%, danger from 80%, as in the terminal. The 5h/7d
  figures exist only for subscription logins. The line drops its last items first when narrow.
- **Shell commands.** A `!` command is stored as user lines wrapped in `<bash-input>` and
  `<bash-stdout>`/`<bash-stderr>` (HTML-escaped); the output line's `parentUuid` is the command
  line's `uuid`. The reader turns them into a Bash tool row and its result, which keeps them out of
  "YOU" cards, the Worked-for time and the tool count.
- **Slash commands.** Typing `/context`, `/cost` or `/mcp` in the panel works: Claude Code answers it
  itself, with no model call (checked with a bare `claude -p` stream-json process; `/help` answers
  "isn't available in this environment"). It is stored as two lines: a user line of
  `<command-name>`, `<command-message>` and `<command-args>` tags, and a separate `system` line of
  subtype `local_command` whose `content` is `<local-command-stdout>` (or `-stderr`) with the answer;
  its `parentUuid` is the command line's `uuid`, and the text can carry terminal colour codes. Until
  1.4.4 the reader dropped the first as noise and ignored every `system` line, so a command
  disappeared and its answer was never shown. Now the command is a normal "YOU" message (`/model
  sonnet`) and the answer is an `EntryKind.COMMAND_OUTPUT` entry, drawn as a `CommandOutputRow` card
  (monospace, colour codes stripped). It is a card of its own, not a folded tool row, because the
  answer is what was asked for.
- **The `/` menu** (`SlashMenuUi.kt`, `SlashCommands.kt`). It opens above the box while the text starts with
  `/` and has no whitespace yet (`slashQueryOf`), and lists what matches; Up and Down move, Tab or Enter
  completes to `/name ` (a space, ready for arguments), Esc closes it. Enter on a command that is already
  typed in full sends it instead, so `/context` then Enter is two keys, not three. Esc closes the menu
  before it stops a running turn. With nothing to pick (still loading, no match) every key but Esc goes on
  to the box, so Enter still sends what was typed. Text the box sets itself (Up recalls an earlier
  `/context`, Tab takes a suggestion, a completed command) goes through `setTextQuietly` and never opens it.
  The list comes from Claude Code: a control request `{"type":"control_request","request":{"subtype":
  "initialize"}}` on a bare `claude -p --input-format stream-json` answers in about a second, before any
  message, with `commands`: `name`, `description` (up to 1.4 kB), `menuDescription` on some, `argumentHint`,
  `aliases` and `builtin`. A tab has no process until its first message, so `SlashCommandCatalog` starts
  one short probe (same binary and `CLAUDE_CONFIG_DIR` as the chat, `--no-session-persistence`), asks, and
  stops it. Its answer is kept per account folder and project for the IDE session, never read twice at
  once, and a failure is tried again after a minute (the menu says "Could not read the command list" and
  Enter still sends what was typed). A command added while the IDE is open needs a restart to be listed.
  The probe runs the user's `SessionStart` hooks like any `claude` start. Built-ins come first, then the
  user's and project's, then plugins' (`name:` prefixed), each A to Z; `doctor`, `color`, `focus` and
  `reload-plugins` are dropped because Claude Code lists them as `terminal_slash_commands` (they do nothing
  under `-p`). Ranking is whole name, name start, start of a part after `:` or `-`, a piece of the name,
  an alias, and last a word of the description (from three letters on), `SlashCommandSearch`.
  The popup never takes the focus (`setFocusable(false)`, the box keeps the caret) and is placed with its
  bottom edge just above the box; nothing is shown while the box is not on screen, but the panel keeps its
  state, which is what the key tests drive. Like the Context picker it has no animation. The popup itself
  (placement, focus staying in the box) is only checked in a real IDE, not by the headless tests.
- **A tool the panel does not have.** A call to a tool no server provides comes back as a
  `tool_result` error "No such tool available: mcp__...". `TranscriptView.noteMissingTool` reacts to it
  once per tool name, only for rows that arrive after the tab has loaded (an old failure in the
  history is not announced), by adding a `NoteRow` with an **Open in Terminal** button. It is placed
  under the text on purpose: beside it, the text was measured at the full width and then lost lines to
  the button. `PANEL_NOTE` alone was not enough: on a long resumed session Claude still told the
  person to type `/mcp`.
- Backend: one `claude -p --input-format stream-json --output-format stream-json --verbose
  --include-partial-messages --permission-prompt-tool stdio` process per tab, started on the first
  message with `--resume <id>`, or `--session-id <uuid>` for a new session, under the account's
  `CLAUDE_CONFIG_DIR`. Changing a picker restarts the process the next time it is idle.
- One rendering path: committed rows always come from the file. Stream events only drive a
  half-written "live" card and an optimistic copy of your prompt, which the real rows replace.
- A tool that needs approval arrives as a `control_request` (`can_use_tool`) and shows as an
  inline card: Allow, "Allow and remember" when Claude Code offered a suggestion, Deny. Without
  `--permission-prompt-tool stdio`, a tool needing approval is denied silently.
- If lines appear in the file that this tab did not cause, the box is disabled until the file has
  been quiet for 8 seconds, with a "Reply anyway" override: two writers to one JSONL interleave
  their histories.

### 3.3 Stats dialog

| Section | Contents | Source |
|---|---|---|
| Overview | Sessions · Messages · Active days /30, account name | in-memory session list |
| Activity — last 14 days | daily column chart, peak labelled, blank days keep their slot; caption with busiest day, days worked, week-on-week change | transcript scan |
| Usage — last 7 days, per account | one card per account: meter, sessions/messages, change vs previous 7 days, prompt/output/cache-read tokens | transcript scan |
| Claude memory (MCP) | coverage meter, commits · files touched · sessions with commits, cache freshness, registration state, awaiting-ingest, tagged/subagent/redacted counts | Python CLI |
| Heaviest sessions | top 5 by message count | in-memory |
| By project / By model / Top branches / Top tags | bar charts; **By model** collapses to a one-line share under 3 models | in-memory |
| Files you return to | top files by number of sessions touching them | Python CLI |
| Tool use | tool calls, **MCP tools grouped by server** | Python CLI |
| Housekeeping | sessions with ≤2 messages (bulk-deletable), never-tagged count | in-memory |

Everything except the usage/activity sections describes the **selected account only**. Usage
reads every account and keeps them in separate cards — there is no combined total.

Charts carry hover tooltips. Bars use one hue: each chart is a single series, so colour
carries no identity and every row is directly labelled instead.

### 3.4 Multiple Claude accounts ("environments")

An environment is `{name, sessionRoot, claudeBinary?, configDir?}`. The dropdown switches
between them; the gear button edits them.

The key insight: a second account is normally **not** a second binary. `claude-work` on this
machine is a **zsh function** that sets `CLAUDE_CONFIG_DIR` — a shell function can never be
launched through `ProcessBuilder` (no `.zshrc` is sourced). So an account is modelled as a
**config directory**, and `CLAUDE_CONFIG_DIR` is threaded into every subprocess: resume,
AI tagging, and `claude mcp add`.

The active environment's `sessionRoot`/`claudeBinary` are **mirrored onto the legacy
top-level keys** in `metadata.json` on every save. That is what lets the Python side read
only those two keys and stay ignorant of environments entirely.

### 3.5 MCP session search

One tick of **Settings → General → session search** does everything: extract the bundled
server, find a suitable Python
(probed, not assumed — macOS ships 3.9 which is too old), create a venv, install the
package, index the history, register with Claude Code, and schedule a refresh via a launchd
agent generated from *this* machine's paths (never a checked-in plist carrying someone's
username). Un-ticking unregisters, and removes the agent unless team sync still needs it.

**A venv can outlive its Python.** The virtualenv's `bin/python` is a link to a Homebrew Python. When
Homebrew drops that version (python@3.13 went away on this machine), the link dangles: the launcher
`bin/claude-session-cache` is still an executable file, so `isInstalled()` said yes, the fingerprint still
matched so `isStale()` said no, and Claude Code listed the server as `failed` in every chat
(`bad interpreter: ... no such file or directory`). `McpRuntime.isBroken()` checks that the link
resolves, `isStale()` returns true for it so the quiet rebuild on opening the panel runs, and `install()`
deletes a broken `.venv` first, because `python -m venv` over a dangling link leaves the link in place.
The Python lookup happens before the delete, so a machine with no usable Python keeps what it has.

There is exactly **one** launchd agent, running `claude-session-cache refresh`. It syncs when
team sync is configured — a cycle that ingests before it exports — and otherwise only ingests,
so the work is never scheduled twice. The schedule follows that split: the configured sync
hours when sharing is on, a single 03:00 pass when it is not. `McpRuntime.reconcileAgent`
migrates installs from the retired two-agent layout, and rewrites nothing when the plist
already matches, because reloading an agent fires `RunAtLoad`.

Both accounts' sessions accumulate in one database, but **every query is scoped to the
selected account** via each session's `source_root` column. Pass `all_accounts=true` to
reach across them deliberately. Secrets are redacted **on ingest**, not on read — a secret
that never enters the database cannot leak out of it.

### 3.6 Automatic tags

Two tiers, and the free one is the default:

**Derived (free, instant, no AI).** Computed on read, never written to `metadata.json` —
persisting them would freeze a branch's ticket id into a session that later moves, and mix
machine guesses into a curated list. So "Untagged" still means *you* haven't tagged it.

- **Ticket id** from the branch, then title, then the first 60 chars of the prompt
  (`feature/PROJ-1234-new-thing` → `#proj-1234`)
- **Topics** from the **title only**: bugfix, tests, migration, refactor, review, deploy,
  ui, api, docs, performance, setup, debug

**AI (paid, manual).** *Suggest tags (AI)* in the context menu — one cheap Haiku call with
only the title and first prompt, never the transcript.

### 3.7 Resume in a terminal

`SessionResumer` opens `claude --resume <id>` in the **reworked** terminal, because that is
what the `+` button creates and it draws with its own colour scheme. Everything reachable
from `TerminalToolWindowManager` — including `createShellWidget` and the no-argument
`createNewSession` — hardcodes `TerminalEngine.CLASSIC`, which paints from the console
colour scheme and therefore looks unlike every other tab (the "blue terminal" bug).

The reworked API lives in a **plugin content module** (`intellij.terminal.frontend`) with
its own classloader, so it is reached reflectively via a classloader borrowed from one of
that module's actions. A `<module>` dependency would be mandatory and would stop the plugin
loading on IDEs without it. Classic remains the fallback; clipboard copy is the last resort.

---

## 4. Design system (`ui/DesignSystem.kt`)

### The palette is computed, not chosen

Both sets pass an OKLCH validator on the lightness band for their own surface, the chroma
floor, colour-vision separation, and 3:1 contrast.

| Role | Light | Dark |
|---|---|---|
| Data / accent | `#3B82F6` | `#3D7DD6` |
| Good (status) | `#0E9F6E` | `#35A382` |
| Attention (status) | `#B45309` | `#BE8B1E` |

Recorded evidence, so this can be re-checked rather than re-argued:

- The **previous** palette failed hard: `#3B82F6` vs `#8B5CF6` was **ΔE 1.3 under
  deuteranopia** — the same colour to a red-green colourblind reader.
- Dark mode has its **own band** (OKLCH L **0.48–0.67**), narrower and darker than light's
  0.43–0.77. Every Darcula-bright value (`#589DF6`, `#4EC9B0`, `#E8B339`) sits outside it.
  Dark steps are *selected*, never an automatic lightening of the light ones.
- Blue↔green is a validated adjacent pair (worst case ΔE 10.6 protan, 18.3 normal), which
  is why the transcript can use them for the two speakers.

**One data hue.** Every chart here plots a single series, so hue variety would be pure
decoration. Green/amber are reserved for state and always ship next to a word. The one
deliberate exception: green marks Claude's turns in the transcript, where nothing is plotted
and there is no status mark to confuse it with.

### Mark specs

- Bars: **rounded data end, square foot on the baseline** (`fillBarFromLeft` /
  `fillColumn`). Rounding both ends detaches short bars from the origin.
- Columns capped at 24px with a 2px surface gap; blank days keep their slot and show a stub.
- Only the **extreme** is labelled directly; the rest live in tooltips.
- Text always wears ink tokens, never a series colour.
- Components: `Card` (rounded surface, optional rail), `StatTile` (figure + accent rail),
  `Chip` (pill, optional colour dot), `RoleBadge` (filled pill + icon), `MeterBar`,
  `HorizontalBarChart`, `DailyActivityChart`.

---

## 5. Build, install, release

### Every iteration

```bash
cd ~/Documents/claude-session-browser
export JAVA_HOME=/opt/homebrew/opt/openjdk@21     # JVM 21 is required

./gradlew compileKotlin                            # fast feedback loop
./gradlew clean buildPlugin                        # -> build/distributions/claude-session-browser-<version>.zip
```

### Install into the running IDE

```bash
# use the folder named after the PyCharm you run (PyCharm2026.3 as of 1.4.12)
PLUGINS="$HOME/Library/Application Support/JetBrains/PyCharm2026.3/plugins"
rm -rf "$PLUGINS/claude-session-browser"
unzip -q -o build/distributions/claude-session-browser-<version>.zip -d "$PLUGINS"
ls "$PLUGINS/claude-session-browser/lib/"          # confirm the new version's jar is there
```

Then **restart the IDE** — plugin classes are loaded once at startup, so an install without
a restart changes nothing. `rm -rf` first is not optional: leaving the old directory in
place means two versioned jars in `lib/` and undefined class loading.

### Release checklist

Work top to bottom. Steps 1–2 must land in the same edit, and step 7 must not be skipped —
an unreleased tag is worse than none, because `git describe` then lies about what a tree is.

**1. Bump the version.** `build.gradle.kts` → `version = "1.1.X"`. This names the zip, so
nothing else needs to know the number.

**2. Write the change-notes.** `src/main/resources/META-INF/plugin.xml` → a new
`<h4>1.1.X</h4>` block at the *top* of `change-notes`, four to eight short bullets in the
voice of the existing entries (what changed for the user, not which class moved). Update
`description` too if a user-visible feature was added or reworded.

**3. Build clean.**

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@21
./gradlew clean buildPlugin        # -> build/distributions/claude-session-browser-1.1.X.zip
```

`clean` is not optional: without it a stale jar from the previous version can survive in the
distribution directory and end up shipped alongside the new one.

**4. Verify the artifact.** Run the block in *Verifying an artifact before sharing* below —
`.py` count, no `__pycache__`, no dev paths, correct version stamp, control assertion passing.

**5. Install and restart**, then actually exercise what changed. If the change touched
`mcp-server/`, confirm the self-update landed in all three places (source copy, venv copy,
live CLI — see *The Python is self-updating*).

**6. Update the docs if behaviour changed.** `README.md` for anything a user would notice,
this file for anything a maintainer would trip over. Add a row to *Version history* (§6).

**7. Commit and tag.**

```bash
git add -A
git commit -m "feat: <what changed>"        # or fix:/chore:, one line + bullets
git tag -a v1.1.X -F -                      # annotated: carries message, tagger, date
git describe --tags                          # must print v1.1.X
git show v1.1.X:build.gradle.kts | grep '^version'   # must print the same 1.1.X
git push -u origin main --follow-tags       # plain `git push` leaves tags behind
```

The tag message should say what the release contains **and** name the zip it matches — that
line is the only thing connecting a distributed build to its source.

**8. Publish the release and point the update-site at it.**

```bash
gh release create v1.1.X build/distributions/claude-session-browser-1.1.X.zip \
  --title "v1.1.X" --notes "<match the change-notes bullets>"
```

Then bump `version` and `url` in `updatePlugins.xml` (repo root) to match, and commit that
change to `main`. This is the file anyone's PyCharm reads for **Check for Updates** — see
*Automatic updates* below. Skipping this step means the release exists but nobody's IDE will
ever be offered it.

**9. Hand over** `build/distributions/claude-session-browser-1.1.X.zip`. First-time
installers use *Settings → Plugins → ⚙ → Install Plugin from Disk…* and restart; anyone who
already added the update-site repository (README, *Get automatic updates*) gets this release
through PyCharm's own updater instead.

### Verifying an artifact before sharing

Always include a **control assertion** — a string known to be present must match — so a
silently failing grep cannot read as "clean":

```bash
ZIP=build/distributions/claude-session-browser-1.2.0.zip
unzip -p "$ZIP" "claude-session-browser/lib/claude-session-browser-1.2.0.jar" > /tmp/csb.jar

unzip -l /tmp/csb.jar | grep -c "mcp-server.*\.py"      # expect 10 (sync.py since 1.2.0)
unzip -l /tmp/csb.jar | grep -c "__pycache__"           # expect 0
mkdir -p /tmp/csbcheck && unzip -q -o /tmp/csb.jar "mcp-server/*" -d /tmp/csbcheck
grep -rn "/Users/" /tmp/csbcheck | wc -l                # expect 0 — no dev paths shipped
grep -rl "claude_session_cache" /tmp/csbcheck | wc -l   # CONTROL: must be > 0
unzip -p /tmp/csb.jar META-INF/plugin.xml | grep -m1 "<h4>"   # version stamp
```

### Checking the plugin against a newer IDE

`./gradlew verifyPlugin` does not work with an IDE you already have installed: with a local IDE
the Gradle plugin (2.9.0) registers it as a second platform dependency and stops with "The
'intellijPlatformDependency' configuration already contains ... IC-2025.2". Run JetBrains' Plugin
Verifier directly instead. Download `verifier-cli-<version>-all.jar` from Maven Central
(`org/jetbrains/intellij/plugins/verifier-cli`), compare it to the published `.sha1`, then, on
**one line**:

```bash
java -jar verifier-cli-1.411-all.jar check-plugin build/distributions/claude-session-browser-1.4.12.zip \
  /Applications/PyCharm.app/Contents -verification-reports-dir /tmp/verifier-reports
```

It creates a report folder in the current directory unless `-verification-reports-dir` is given.

### The Python is self-updating (important)

`McpRuntime.install()` is idempotent and does `pip install --upgrade`, but for a long time
**nothing re-ran it**: the enable path only calls it when the server is *not* installed. The
package installs non-editable, so copying files into the install dir does not update the
venv either. Result: a server installed once stayed at that version through every later
plugin update, and any new query the plugin asked for silently returned nothing.

Now `McpRuntime.isStale()` compares a **SHA-256 over the bundled Python's contents** (not
the manifest — editing a query changes no filenames) against `.bundle-version` on disk, and
`SessionBrowserPanel.upgradeMcpIfStale()` re-runs the install in the background when the
panel opens. Silent unless it fails.

**So: after changing anything in `mcp-server/`, a plugin reinstall + IDE restart is enough.**
Verify it landed:

```bash
MCP="$HOME/.claude-session-browser/mcp-server"
grep -c "<new symbol>" "$MCP/src/claude_session_cache/queries.py"
grep -c "<new symbol>" "$MCP"/.venv/lib/python*/site-packages/claude_session_cache/queries.py
"$MCP/.venv/bin/claude-session-cache" stats | python3 -m json.tool | head -20
```

All three must agree — the source copy, the venv copy, and the live CLI.

### Automatic updates (custom plugin repository)

The plugin does not check the network for its own updates in code — no custom downloader,
no reflection into internal Plugin Manager classes (the terminal saga in §7.1 is exactly the
kind of trap that would invite). Instead it rides PyCharm's own update machinery via a
**custom plugin repository**: a small XML descriptor, `updatePlugins.xml` at the repo root,
hosted at

```
https://raw.githubusercontent.com/thanmay-strativ/claude-session-browser/main/updatePlugins.xml
```

Anyone who adds that URL once under *Settings → Plugins → ⚙ → Manage Plugin Repositories*
(README, *Get automatic updates*) gets this plugin folded into PyCharm's normal **Check for
Updates** — found, downloaded, verified and installed on restart, same as a Marketplace
plugin.

Keeping it working after every release is step 8 of the checklist above: bump `version` and
`url` in `updatePlugins.xml` to the new tag and zip, and make sure that exact zip is attached
to the matching GitHub Release — `url` must point at a release asset, not the repository
itself. `since-build`/`until-build` in the descriptor should track `build.gradle.kts`'
`ideaVersion` block.

---

## 6. Version history

| Version | Change |
|---|---|
| 1.1.3 | Environment dropdown: switch Claude accounts, add/remove, per-account binary |
| 1.1.4 | `CLAUDE_CONFIG_DIR` per account; resume/tag/MCP all act as that account; per-account MCP toggle |
| 1.1.5 | Daily refresh agent auto-installed; per-account search scoping; account breakdown |
| 1.1.6–1.1.11 | The terminal-appearance arc (see §7.1) — ended with the reworked terminal reachable via a borrowed classloader |
| 1.1.12 | Redesigned session list + transcript; 7-day usage per account; token counts; top branches; colour-blind-safe palette |
| 1.1.13 | Automatic tags; ticket id from branch; files-touched dropdown; copy paths; search matches branches |
| 1.1.14 | Resume arrow clears the scrollbar; files-touched button layout; YOU/CLAUDE badges; stronger YOU background |
| 1.1.15 | Search field states its own scope |
| 1.1.16 | Play button moved to the row start — clear of the scrollbar, bigger, and actually working |
| 1.1.17 | Daily activity chart; week-on-week change; active days; heaviest sessions; files you return to; commits + cache freshness; housekeeping; filler tiles dropped; **session cache self-updates** |
| 1.1.18 | Tool use split, MCP tools grouped by server |
| 1.1.19 | Branch always visible on a row; shortens instead of disappearing; detached `HEAD` shown |
| 1.2.0 | **Team knowledge base**: schema v4 `owner` column; `export`/`import`/`sync` CLI (per-session JSONL in a private git repo, tombstones retract held-back sessions); `scope` on the MCP search tools plus a configurable default; one launchd agent (`refresh`) doing both indexing and sync; sync status strip with countdown; "Share with team" per session; export filters (min messages, max age), pause, custom redaction patterns, failure notifications; redesigned settings/health/toolbar; MCP registration covers every account; auto-tagger stdin/stderr fix |
| 1.2.2 | Team sync no longer stays blocked when gitleaks flags a non-secret shape (e.g. a Figma `fileKey=`) — `_gitleaks_clean` now scans with a bundled allowlist config instead of gitleaks' bare defaults; the Health tab's scheduled-job status decodes launchd's raw wait status instead of printing it (a script exiting 1 no longer reads as "status 256") |
| 1.3.0 | **Conversation tab**: reply box (send, stop, history, model/effort/mode pickers) over a headless `claude -p` stream-json process; live follow of the transcript file; inline Allow/Deny cards; one-line tool rows, diffs, "Worked for"; Jump to latest; search highlighting; "+ New session"; list shows Active sessions, refreshes every 10s keeping its expansion and selection, and re-reads only changed files; tab dispose now stops its timers and process; headless snapshot test harness |
| 1.4.0 | **Attachments and a status line**: paste a copied image (Cmd+V), drop files, or use `+` in the reply box (images sent as image blocks, other files as an `@path` Claude reads, up to 10); model chip and dropdown show versions (`ModelNames`); line under the box with context used/window, 5h and 7d usage from `rate_limit_event`, tool calls, uptime, folder and branch (`ChatStatus`); `!` shell commands shown as Bash rows and kept out of tool counts and "Worked for"; session list hover and press feedback |
| 1.4.1 | **Context picker and suggested prompts**: the paperclip opens a Context picker over the session's files and folders (`ProjectFiles`, `ContextPickerUi`), folders attach as `@folder` chips; Claude Code's `prompt_suggestion` shows as grey text in the box (Tab or Right arrow); 5h and 7d read from `claude -p /usage` (`UsageProbe`); Cmd+V registered as an IDE action on the box; code panes no longer paint black on the dark theme; Stop is not an error, a turn ends with its `result` instead of a count of sends, and a saved message removes every early copy |
| 1.4.2 | **Stop is Ctrl+C**: Enter on an empty box no longer stops a turn (it only ever sends); Ctrl+C stops it (off the Mac only when no text is selected, since it is Copy there); Esc and a click on the round stop square still stop it, and the button's tooltip says which key |
| 1.4.3 | **Stop only by Ctrl+C, and fewer dead ends**: the round button never turns into a stop square any more (it only sends) and the hint under the box says "Ctrl+C to stop" while Claude works; the chat process gets `PANEL_NOTE` so Claude explains that the Artifact tools, sign-in connectors and `/mcp` need a terminal and points to Open in Terminal; `McpRuntime.isBroken()` rebuilds the session search venv when its Python link dangles, and the Health tab reports it |
| 1.4.4 | **Slash commands and a note for missing tools**: a typed `/context`, `/cost` or `/mcp` shows as your message and its answer (`system` / `local_command` line, `EntryKind.COMMAND_OUTPUT`, `CommandOutputRow`) shows under it, where both used to vanish; a failed call to a tool the panel does not have adds a `NoteRow` with an Open in Terminal button (`noteMissingTool`) whatever Claude says |
| 1.4.5 | **The `/` menu**: typing `/` in the reply box lists Claude Code's commands (`SlashMenuPanel`, `SlashMenu`), read once per account and project from a short `claude -p` asked to `initialize` (`SlashCommandCatalog`), ranked by `SlashCommandSearch`; Tab or Enter completes, Enter sends a command already typed in full, Esc closes it before it stops a turn; `ClaudeBinaryLocator.commandLine` is the one place a `claude` command line is built |
| 1.4.6 | **Artifact tools in the panel, a list that opens at once**: every `claude` the plugin starts gets `CLAUDE_CODE_ENTRYPOINT=claude-vscode`, which loads the Artifact tools and the `claude-artifacts` server (`PANEL_NOTE` and the missing-tool note no longer send people to a terminal for them); `ClaudeSessionScanner.shared` saves its summaries between IDE starts, reads a grown transcript on from `readBytes` and reads files in parallel (first list 6.7 s to 2.6 s, later starts 16 ms); a refresh with the same list only repaints and one with changes keeps the scroll position; the session cache server is pinned to `mcp<2`, since mcp 2 renamed `FastMCP` and the server crashed on start |
| 1.4.7 | **Bare web addresses are links**: `Markdown.BARE_URL` lifts an address written out in a reply (not a `[text](address)` target, not in a code span) out like a code span, so the `_` and `*` in it are not read as italics, and puts it back as `<a href>`; a full stop or comma after it stays outside; `MarkdownTest`; **a calmer list and conversation**: project rows drop the count pill and the rule after the name, session rows grow to 52px with no divider, the play button is a muted triangle until pointed at, and hover or selection is an inset pill; Claude's replies lose their card (`Card(outlined = false)`), the speaker pill becomes a dot and "Claude" / "You", Copy shows under the pointer only, reply text is one size larger and rows sit 14px apart; `SessionListSnapshotTest` |
| 1.4.8 | **Hover and selection line up**: the list rows stop painting their own hover and selection pill; `TreeHoverListener.DEFAULT.addTo(tree)` lets the IDE's tree look paint both from the tree's left edge; `SessionListSnapshotTest` renders with `DefaultTreeUI` and a real hovered row; **a two-row conversation header** (title and buttons, then facts and a 260px search box), about 80px instead of 150px; **a message sent while Claude works shows in place**: `queued_command` attachment lines are read as your message, so its early copy no longer sits stuck at the bottom; **a working line** slides along the top of the reply box while a turn runs; **pictures no longer draw over the reply box** while scrolling (`clip(shape)` instead of `clip = shape`) |
| 1.4.9 | **Claude in Chrome works in the panel**: `chatArguments` passes `--chrome` when the account's `.claude.json` has `claudeInChromeDefaultEnabled` on (`chromeDefaultEnabled`), because `claude -p` ignores that setting and loaded no Chrome tools, so a chat could not run a browser test the terminal could; `ChatArgumentsTest` |
| 1.4.10 | **Claude's questions are a picker**: an `AskUserQuestion` is shown as `QuestionCard` (option rows, multiple choice, an Other box, Send answer, Skip) and the answer goes back as `updatedInput.answers`, instead of the "cannot show yet" note; `AskedQuestions.kt`; `ActionChip` can be disabled; `ProseText` takes a measuring margin for bold text; `QuestionCardTest`, `AskedQuestionsTest`, an opt-in live test |
| 1.4.12 | **The model list follows new models**: Opus 5.6 and Sonnet 5.6 replace the 5.5 rows in `ModelNames.CHOICES`, and a saved 5.5 pick moves up to its replacement (`ModelNames.SUPERSEDED`); Fable 5.2 stays but Claude Code asks for usage credits to run it; `ModelNamesTest` |
| 1.4.11 | **A question always shows**: the picker appears as soon as Claude writes the question (`ChatListener.onQuestionAsked`), not when Claude Code asks for the answer, so a notch app holding the question no longer hides it; the card connects to the request when it comes (`QuestionCard.bind`, `PermissionRequest.toolUseId`), says what it is waiting for, and leaves if the question is answered elsewhere; an answered question reads as its question in the history; **the conversation stays on its last row when the reply box grows** (a pasted picture hid Send answer); `QuestionCardTest`, `ChatEventsTest`, `ClaudeTranscriptReaderTest`, `TranscriptSnapshotTest` |

---

## 7. Bugs found, and their actual root causes

Kept because each one cost real time and none of them was the obvious explanation.

### 7.1 The "blue terminal" (1.1.6 → 1.1.11)

Resumed sessions opened in a differently-coloured terminal with fewer features. Four wrong
fixes preceded the right one. The real chain, established from bytecode:

- `TerminalOptionsProvider$State` defaults to `REWORKED`, but `createShellWidget` and the
  no-arg `createNewSession()` **hardcode CLASSIC**.
- Classic paints from the console colour scheme; reworked has `ReworkedTerminalColors`.
- The reworked implementation ships in
  `plugins/terminal/lib/modules/intellij.terminal.frontend.jar` — a content module with its
  **own classloader**, so the Terminal plugin's main loader raises `ClassNotFoundException`.

Two methodological lessons, both mine: I inferred from API shapes instead of reading the
working example on the machine, and I twice concluded "this build has no reworked terminal"
without searching `plugins/terminal/lib/**modules**/`. The failure reason was in `idea.log`
the whole time.

### 7.2 Resume arrow: overlapping *and* not working (1.1.14 → 1.1.16)

Two independent bugs wearing one symptom:

- The IDE draws **overlay scrollbars on top of the viewport**, so `visibleRect.width` still
  includes the strip the scrollbar covers. An arrow at the right edge sat under it.
- The painter used a width computed fresh on each render; the click handler used
  `bounds.width` from the tree's **cached layout**. Those update at different times, so
  after a resize the target could sit somewhere other than the arrow. "Both read the same
  row width" was wrong — they read it at different *moments*.

Fixed by anchoring to the row's **start** (`bounds.x`, the indent), which both the painter
and the hit test get from the same place and no resize can shift.

### 7.3 `claude-work` is not a binary

The environment editor rejected `claude-work` as "not an executable file". Correct: it is a
**zsh function** in `~/.zshrc`. The whole "second account = second binary" model was wrong;
see §3.4. This also surfaced a latent bug — `claude mcp add` and the MCP checkbox both read
`~/.claude.json`, so on the work account the toggle was reading and writing the *personal*
account's config.

### 7.4 `no such column: source_root`

A new `CREATE INDEX` was placed in `_SCHEMA`, which runs **before** the `ALTER TABLE`
migrations. It passed on a fresh database and broke every existing one. Indexes now live in
`_INDEXES`, executed *after* `_apply_version_migrations`.

### 7.5 Tags fired on the wrong sessions

Keyword matching by substring missed `"how to fix?"` (`"fix "` needs the trailing space to
avoid false hits, which fails at end-of-string) → switched to whole-word patterns. Then
scanning the opening prompt as well lifted coverage 34% → 42% but tagged **"Write standup
update"** and **"Plan remaining work for today"** as `#api`, off a passing mention. Dropped
prompt-scanning: one wrong tag makes filtering by tag untrustworthy, while a missing one
costs nothing you can't add by hand.

### 7.6 Sandbox tooling lied

`ps`/`pgrep` failed to see a running PyCharm (osascript/System Events worked); `lsof` showed
jars from a dead process holding deleted files; log rotation made a version check look
empty; the shell rewrites `grep` to ripgrep so `\|` alternation breaks (use `-E`).

---

## 8. How things were verified

Up to 1.2.x the UI could not be screenshotted from the working environment, so logic was
validated against **real data** instead of assumed. From 1.3.0 there is also a headless render
harness (`src/test/.../ui/SnapshotSupport.kt`): a test builds a component, lays it out and paints it
to `build/snapshots/*.png`, which can then be looked at. It covers the conversation at wide and
narrow widths, expanded rows, the input bar idle, running and blocked, the permission and live
cards, the Jump pill, and the session list rows. `./gradlew test` runs it all.

- **Plugin Verifier 1.411 against PyCharm 2026.3 (build 263.7307.206)**: compatible. One deprecated
  call, `FileEditorManager.openFile(VirtualFile, boolean)` in `SessionBrowserPanel.openTranscript`,
  and a note that `until-build 299.*` is not a real build number (left as it is, on purpose). Not
  verified against 242 to 251, the lower end of the declared range.
- **The headless chat process** is covered by `ClaudeChatProcessLiveTest`, which sends a tiny text
  prompt and then a red square as an image block to the real CLI (model picked by full id), and
  checks the reply lands where `NewSession` said it would, that the model saw the image, that the
  stored image reads back, and that a context window arrives. It spends a few tokens, so it only
  runs with `CLAUDE_LIVE_TEST=1`. A second live test, for a multiple-choice question, needs
  `CLAUDE_LIVE_QUESTION_TEST=1` as well (see "Claude's questions").

- **Palette** — run through an OKLCH validator, not eyeballed. Numbers in §4.
- **Per-account scoping** — proven on a copy of the real 73MB cache: migration attributed
  640/640 sessions with 0 unattributed; after ingesting the work account, 0 rows leaked into
  the personal account's queries, while `all_accounts=true` returned 50 hits.
- **Tag rules** — replicated in Python over 60 real sessions before being written in Kotlin;
  this is what caught the `#api` false positives.
- **Activity/delta** — replicated over the real transcripts: 6,277 messages this week vs
  7,382 the previous week (−15%), 13 of 14 days worked, peak 3,167 on Aug 2, one blank day.
- **Branch availability** — 34/40 recent sessions have a real branch, 5 detached `HEAD`,
  1 absent. This is what revealed that hiding `HEAD` looked like a bug.
- **New SQL** — run through the real `cache_stats()` function against a copy of the live
  88MB database, not just as raw SQL.
- **Shipped artifacts** — every release grepped for dev-path leaks with a passing control
  assertion.

Representative current numbers: 462 primary sessions · 70,518 messages indexed ·
2,211 files touched · Bash 10,441 / Read 7,644 / Edit 5,999 calls ·
the most-revisited single file appeared in 57 sessions.

---

## 9. Gotchas for future work

- **`JBUI.scale()` everything.** Raw pixel values break on HiDPI.
- **Variable tree row heights** need `tree.rowHeight = 0`, and the tree **caches** row
  sizes. A `ComponentListener` re-sets `rowHeight` on resize to invalidate that cache
  without disturbing expansion state.
- **`getPathBounds().width` is the cached layout width**, not what the renderer just
  painted with. Never derive a hit target from it — anchor to `bounds.x`.
- **Overlay scrollbars** overlap content; reserve `verticalScrollBar.width` with a floor.
- **`BorderLayout.WEST` keeps its full preferred width**, so unbounded content there slides
  under an `EAST` component. Cap `maximumSize` on labels that can grow.
- **`FlowLayout` under-reports height when it wraps** — bound the item count instead of
  relying on wrapping.
- **Non-public bridge classes**: `TerminalWidget` is implemented by
  `JBTerminalWidget$TerminalWidgetBridge`; reflecting on the impl fails with an access
  error. Dispatch through the public interface.
- **Gson + Kotlin**: a data class with *all* parameters defaulted gets a synthetic no-arg
  constructor, so Gson applies defaults instead of Unsafe-allocating. Verify with `javap -p`
  when adding fields to a persisted class.
- **`uv`-created venvs have no `pip`** — use `uv pip install --python .venv/bin/python .`.
- **Never write `AllIcons` names from memory** — compile to confirm they exist.
- **A headless layout needs several passes.** A wrapped paragraph's height depends on the width
  its parent gave it, and a parent lays out before it has done so. One `doLayout` sweep leaves
  text clipped; a real window re-validates until it settles, and `SnapshotSupport.render` does
  the same (four sweeps).
- **`JTree.reload()` collapses everything and drops the selection.** The list refreshes every 10s,
  so `rebuildTree(keepView = true)` records which groups are open and which sessions are selected
  and puts both back. A group that was not there before opens, so a session started in a new
  folder is not hidden.
- **A property whose initializer refers to itself needs an explicit type.** `inputBar`'s listener
  calls `inputBar.setBlocked(...)`; without `: ChatInputBar` Kotlin reports a recursive type
  problem and an unrelated "unresolved reference".
- **Claude Code names a project folder after its working directory with every character that is
  not a letter or digit turned into `-`** (checked against 32 real folders, and by a real run).
  Use the canonical path: on macOS a temp directory is under `/private/var`, not `/var`.
- **Two writers to one transcript interleave their histories.** Hence the "active in another
  window" guard on the input box.
- **A tool that needs approval is silently denied in headless mode** unless the process is started
  with `--permission-prompt-tool stdio`; allow rules in the user's settings hide this, because
  those tools never need to ask.
- **Adding a Python query** means: `queries.py` → `cache_stats` dict key → Kotlin parse
  (tolerate absence) → UI section → reinstall → restart → verify all three copies (§5).

---

## 10. Known limitations / open items

- **Visual verification is headless only.** The snapshot harness (§8) shows layout and spacing
  but not a real IDE: fonts, theme switching and the tool-window chrome are as the test platform
  gives them. The list toolbar as a whole is not rendered, only its rows.
- **Derived vs manual tags look identical** in the row chips. Distinguishing them (e.g. a
  dot on manual ones) is unbuilt.
- **AI tagging is per-session only.** No bulk "suggest tags for selection" — deliberately,
  since running it across hundreds of sessions spends real money silently.
- **No cost estimate in stats.** Tokens are collected, but hardcoded prices go stale and on
  a subscription token counts are not dollars. A confidently wrong money figure is worse
  than none.
- **Tool-use split is all-time**, not windowed — that is what the cache gives cheaply.
- **Sessions with no `gitBranch` field at all** show nothing in that slot (1 of 40 recent).
- **The repo is public**, so anything committed is published. Examples in these docs use
  placeholders (`/Users/YOUR_USERNAME`, `PROJ-1234`) rather than real paths or ticket ids —
  keep it that way. Commits are authored under a GitHub noreply alias, not a real address.
- The 10s auto-refresh lists every transcript folder and stats each file, and reads only the ones
  that changed. Cheap at ~460 sessions, unmeasured at several thousand.
- **The conversation is not virtualised.** A 600-turn session is about 21,000 components, which
  resizes in roughly 65ms. Past a few thousand turns it would need a virtual list.
- **A question that is not shaped like a picker** (no readable question, which Claude Code does not
  send) is refused with a note and Claude is told to ask in plain text; see "Claude's questions" above.
- **Replying needs the session's folder.** If the original working directory is gone, `claude
  --resume` cannot find the session from the fallback directory and the note shows its error.
- **Pasting an image is proved with Swing's own paste on a real clipboard, not by pressing ⌘V in a
  real IDE.** The box also registers the IDE's Paste shortcut as its own action
  (`installPasteShortcut`, a component-bound `DumbAwareAction`), which the IDE runs before Swing sees
  the key; it reads `CopyPasteManager`, attaches an image or files, and otherwise calls
  `JTextArea.paste()`. Each press writes `Paste pressed in the reply box (clipboard offers ...)` to
  `idea.log`, so a press that reaches nothing is visible as the absence of that line.
  `testPastingTheImageOnTheRealClipboard` (opt-in: copy an image, then
  `CLAUDE_CLIPBOARD_TEST=1 JAVA_TOOL_OPTIONS=-Djava.awt.headless=false ./gradlew test --tests
  '*RealClipboard*'`) runs `JTextArea.paste()` against the machine's clipboard on the JBR. The IDE
  skips a disabled action and passes the key on, and `$Paste` is disabled for a plain text area
  (`BasicUiDataRule` only supplies a `PasteProvider` when an `Editor` is in the context), so ⌘V
  should reach the text area's `TransferHandler`. Every paste that carries an image or files writes
  one line to `idea.log` (`Reply box took ...` or `... pasted the text and left the copied image`),
  and a clipboard read that fails is logged as a warning, so a paste that does nothing can be traced.
  A copied image counts when no text came with it, or only its own address or file name (what a
  browser adds); other text means the text was meant (a spreadsheet puts both).
- **The usage figures depend on the wording of `claude /usage`.** It is prose for people, not
  JSON, so `UsageText` reads two known lines and shows nothing when they change; the 5h and 7d
  chips then appear only after a reply (the `rate_limit_event` path is unaffected). The opt-in live
  test `testTheLimitsCanBeReadWithoutSendingAMessage` catches a format change.
- **Motion ignores the OS "reduce motion" setting.** The few animations (input growth, the Jump
  pill, the send button press) are all under 150ms and can be disabled with `Motion.enabled`.
- **The panel's own changes (Active marker, New session menu, refresh keeping its view) are covered
  by a row snapshot and by reading the code, not by driving the real tool window.**
