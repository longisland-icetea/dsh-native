# What the web client has that this app does not

An audit of the desktop web client's surface, compared against this app. Written
after a question asked while the app was closed never reached it, which turned out
to be one instance of a broader question: which parts of the harness does this
client actually cover?

Method: the web client ships as 76 `dsh-client-*` packages under
`@deepseek-ai/dsh`. Their `lib/types/**/*.d.ts` are readable and their
`lib/client.js` bundles keep identifier names, `//#region` source markers and
locale dictionaries, so the UI inventory below is quoted from the client itself
rather than guessed. Every claim about this app was checked against its source;
where an entry says "not rendered" it means no code path produces it.

This is a gap list, not a plan. Nothing here is scheduled.

## Aligned

Checked, and not gaps:

- Session list grouped by workspace, newest first, archived set from the Host,
  unread and running marks.
- Transcript: user and assistant text, hand-written Markdown (headings, lists,
  quotes, fenced code with highlighting, tables), tool call and result rows,
  todo panel, delivered-files card with preview, notices for machine-produced
  `user/message` traffic, turn outcomes.
- Live session state over `api-session/status` / `activity` / `added` / `removed`,
  and the archive frame.
- Model and reasoning-effort picker, `/compact`, cancel a running turn.
- Approvals: allow once / reject, with the asker's reason.
- Questions: the full one-question-at-a-time pager, per-question skip, custom
  text, plan-review classification, validation, and the exact answer payload.
- Deliverable preview: a Markdown deliverable is laid out as a document by the
  same renderer a transcript message uses, anything else as source, and a page
  the Host cut short says so; image zoom, jump-to-newest, Load older, transport
  log, new-session button, reconnect and resubscribe.
- A reply's own file references, which is now the harness's primary delivery
  surface: `![Description](<path>)` is drawn in place (read through
  `workspaceFiles/readBytes`, decoded downsampled), `[Description](<path>)` and
  inline file links open the preview sheet, a `#L24-L30` anchor is named in the
  sheet's title, and a relative destination resolves against the session's
  working directory in a message and against its own folder inside a previewed
  document — the two rules the web client's `resolveWorkspacePath` and
  `markdownImageUrl` state. An `http(s)` link goes to the browser; a fragment or
  a foreign scheme opens nothing.
- Token usage, context pressure with its breakdown, the pending-message queue
  with steer/edit/remove, and the `/` command menu built from `commands/list`.
- A sent message is on screen before the Host has read it, the way the web's
  submission echo works: the composer mints the prompt's `rpcId`, the row is
  drawn as the reader's own (dimmed, with a line saying whether it is still on
  its way), the durable message retires it by that identity, and a message the
  Host discards says so instead of disappearing. The web's version of this is
  `beginSubmission` / `pendingSubmissions` plus the host-authoritative pending
  steering bubble; this one reads the discard from the durable inbox mirror
  instead of from the transient queue frame, which the Host does not always
  re-send.
- Live assistant text while a turn streams (`text-delta` chunks into the live
  bubble, dropped again when the message commits).
- Attachments: a picked file uploads with progress and retry, a message shows what
  it carried, an image opens the stored pixels, and a file that had not finished
  uploading keeps the message from being sent.

## High impact

Things a phone user hits, in the order they are likely to matter.

### 1. Reasoning is thrown away

The web renders each reasoning block as a collapsible "Thinking" disclosure with
a live tail line while streaming (`ReasoningRow`, `message.think`,
`data-variant="think"`). This app's block parser keeps only `type == "text"`, so
the model's reasoning is not hidden — it never enters the transcript. On a phone
this is the largest amount of content the client discards.

The web also renders a `system/message` as a disclosure ("System prompt" /
"System prompt update") that expands to the exact model-facing text. The app
parses those events for the session title and nothing else, so a system-prompt
update is invisible in the conversation.

### 2. Token usage and context pressure

**Done.** A context ring sits beside the model chip, fed by `contextPressure` and
opening a breakdown of conversation / tool definitions / system prompt with the
session's totals. Each turn's cost appears under the turn it belongs to, from
`assistant/message.usage`, and opens the per-turn dialog (cached input, cache
write, output, reasoning share, cache-hit percentage). Nothing is polled: the
`session/control` stream carries the projections, and the session list seeds them.

### 3. The message queue

**Done.** A queue dock above the composer lists what is waiting, from the Host's
own `inbox` projection on `session/control` — the list a message is in *is* its
placement, `next-step` (being folded into the running turn) before `next-turn` —
with per-row **steer**, **edit** and **remove** over `session/updateQueue`. Editing
reuses the composer rather than growing an input inside the row, and a steered
message appears as a `STEERING` row until the Host retires it into the log — the
acknowledgement that it arrived. Sending while the agent is busy steers by default;
a long press on send offers "queue for next turn".

### 4. Slash commands

**Done.** Typing `/` at the start of the composer opens a menu built from the
Host's `commands/list` — six built-ins in this deployment, and any the deployment
adds. A command that declares no input (`compact`, `export`) runs on pick; one
that declares a hint (`permission`, `plan`, `goal`, `feedback`) inserts its name
and waits for its argument, with the hint shown beside it.

### 5. No attachments: no images and no files

**Done.** The composer has a paperclip; the picked document is copied into app
storage and streamed to the Host over the raw route
(`POST /api/session/uploadFileBinary`, `application/octet-stream`), with a progress
percentage on its chip and a retry for a failure. The two representations are the
web's: an image travels inline as a base64 `{type:"image"}` part, everything else
by receipt (`{type:"file",receiptId}`), and an image whose type or size the Host
would refuse is uploaded as a plain file instead. The message's bubble shows name
and size, an image opens full screen through `session/attachment`, and a send
retried from the outbox still carries its files. What remains web-only: drag-and-
drop and paste (a phone has no drag target, and a pasted file is rare there), the
`fileUploads/upload` base64 Remote fallback (the streaming route is what a phone
wants), and the web's per-limit error copy — past the Host's 20 MB image cap this
client uploads the image as a file rather than refusing it.

### 6. Workspace and session management

The web offers rename session (`session/rename`), fork session at the last
completed turn (`session/fork`), rename and delete a workspace
(`workspace/rename`, `workspace/delete`), add a workspace through a directory
picker, and drag-reorder sessions and workspaces. The app can create and archive
a session and switch between existing groups, and does not call `session/rename`,
`session/fork`, `session/search` or any `workspace/*` method except
`archiveSession` and `follow`.

### 7. Session search

`session/search` merges title/workspace matches with ranked content matches, with
snippets and a truncation notice. With 80+ sessions in this deployment the drawer
is a scroll; search is the feature that makes the list usable again.

## Medium

- **`llm/retry` status.** The web shows "Waiting to retry model request",
  "Retrying model request ({retry}/{maximum}) · {seconds}s" and a failure reason.
  The app draws one note per failed attempt now — `retrying (attempt 1 of 5) after
  TRANSPORT: …`, which is the reason and the count — but it is a line in the
  transcript rather than a status: neither the wait before the next attempt nor
  the countdown during it has a surface.
- **Plan review presentation.** The app infers a plan review from a heuristic
  (one question, has `detail`, at most two options, not multi-select). The web
  requires `intent.kind === 'plan-review'`, the approve label from `intent.approve`,
  and renders a dedicated card: **Approve / Refuse / Chat about it**, where the
  plan is Markdown and "Chat about it" cancels and returns to the composer. The
  app's `QuestionItem` does not model `intent` at all, so it can both miss a real
  plan review and claim one that is not.
- **Inline-code file mentions.** The web resolves a `` `path/to/file.md` `` code
  span against the turn's produced and delivered paths and makes it openable
  (`chatFileMentions`, with a basename match when the token is not a full path).
  The app opens the *links* a reply writes — which is what the harness's own
  instructions ask for — but a bare code span naming a file is not a reference it
  recognises. The turn's produced paths (from `write`/`edit` calls) are not
  tracked either, so there is no card for a turn that wrote files without calling
  `present`.
- **Question card chrome.** The web can collapse/expand the card and dismiss the
  whole request ("Dismiss all questions", which rejects the waterfall). The app
  has neither; the card can only be answered or skipped question by question. The
  web also renders `question.detail` as Markdown and strips a trailing
  "(Recommended)" suffix for display only, marking it with a badge. The app
  renders `detail` as plain text truncated at 600 characters.
- **Settings.** The web's Settings has General / Models / Plugins / Agent presets,
  over a Host-driven schema: language (English/中文), appearance and font size,
  the busy-Enter preference, provider and model editing with credentials, plugin
  configuration, and agent-preset management. The app's Settings is a connection
  dialog only. Two of these are phone-relevant: **language**, because the app's
  UI is English while the harness ships a Chinese locale, and **font size**.
- **Jobs, schedule, subagents, workflow.** The app has the jobs half: a
  running-tasks button in the header, fed by the Host's `job/list` roster, opening
  a list of live jobs with kind, elapsed time and status, plus the running
  subagents of the open session with a jump into the child session. The web's
  version also has a reminder catalog, per-row subagent tokens and duration, a
  workflow-run panel, and a goal bar with pause/resume/edit/clear, none of which
  the app has. It does show `goal/change` as a transcript note, so a goal set,
  rewritten, paused, resumed, completed, blocked or cleared leaves a line where the
  reader is already looking — reading the goal, though, not steering it.
- **Access mode.** The web switches the permission preset per session
  (`/permission`, with a risk-confirmation dialog for Full access) and sets the
  default for new sessions. The app shows `permission/preset` as a note but cannot
  change it.
- **Transcript display mode.** The web can render completed turns "Normal" or
  "Compact" (`settings.transcript`). The app has one rendering; its per-row
  collapse is the coarse equivalent.
- **Transcript affordances.** Per-message copy, "branch into a new conversation"
  from the last completed turn, jump-to-turn on a turn rail, turn process
  disclosure ("{n} tool calls · {n} messages"), and a Normal/Compact display mode.
  The app has load-older, jump-to-newest and collapse, and none of these.
- **Tool card bodies.** The web renders per-tool cards from structured metadata
  that the Host persists **in the session log**: `tool/result.meta` carries
  `{diffs}` for `write`/`edit` (`oldText`/`newText` hunks), `{path, lines, lang}`
  for `read`, `{files: [{path, matches}]}` for `grep`, `{paths}` for `glob`,
  `{sources, answer}` for `web_search`, and an exit code for `bash`. The app
  never reads `meta`, so diffs and structured results are discarded and every tool
  is a label plus output text. The data is already in the events the app stores —
  this is a rendering gap, not a protocol one.
- **`assistant/attempt` is unhandled.** The web records a committed-no-message
  attempt; the app renders nothing for it, so a step that produced only tool
  calls can look like it did nothing.

## Tradeoffs, not gaps

Worth stating so they are not mistaken for omissions:

- **Steering.** The app now sends `mode: "steer"` for every prompt. The web
  decides per gesture from a user preference (`BusyEnterBehavior`, default
  `queue`, with Cmd/Ctrl-Enter using the other). One default is the right shape
  for a phone; a preference is the right shape for a desktop.
- **Right sidebar and layout.** Files tab, document preview tabs, split panes,
  floating panes, drag-resizable columns, Open-In-App. These are desktop
  affordances; the app's full-screen conversation with a drawer is the mobile
  equivalent, and its own file preview covers the common case. The document
  preview itself is aligned as far as rendering goes — the web's is the same
  `MarkdownText` primitive a message goes through, and so is this one's — but not
  as far as paging: the web's viewer accumulates pages and offers "Load more"
  while `eof` is false, where this app reads one page per tap and marks a page
  the Host cut short.
- **Markdown.** The app's renderer is a deliberate hand-written subset (no
  footnotes, no task-list checkboxes, no definition lists). Mathematics is *not*
  a gap: a block carrying it goes through a bundled KaTeX in a WebView, the same
  renderer the web client uses. Footnotes and checkboxes are cheap to add if they
  are missed.
- **Settings schema.** The web's settings UI is generated from a Host schema, so
  third-party namespaces appear without client changes. The app has no settings
  renderer, which is why every settings surface is a separate feature here.
- **Fixed row kinds, and a silent fallback.** The web transcript is assembled from
  ~14 keyed node kinds plus a keyed per-tool card registry, so a tool or content
  block it does not know still gets a generic card. This app has a closed set of
  row types and skips an unrecognised content block without a trace — which is
  how the reasoning blocks went missing without anyone noticing. A generic
  "something arrived that this build does not render" row would have made the gap
  visible the first time it happened.

## Remaining, in the order worth doing

Reasoning blocks are now the largest single loss: the block parser keeps only
`type == "text"`, so the model's thinking never reaches the transcript, and
`system/message` is parsed for the session title alone. After that: attachments
(no way to send a screenshot), `tool/result.meta` (diffs and structured results
are in the events already), then session and workspace management (rename, fork,
search, delete).
