package io.github.longislandicetea.dshnative

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.contentOrNull
import java.util.UUID
import android.util.Log

/**
 * A Host call waiting for this client.
 *
 * Approval prompts and user questions arrive as waterfalls on `$events`; the
 * answer is the listener's return value, sent back through `$events/result`.
 * Until it is answered the agent stays blocked, so these are the only items the
 * UI must never let a user miss.
 *
 * One question in a user-questions request.
 */
@Serializable
data class QuestionItem(
    val id: String,
    val question: String,
    val detail: String? = null,
    val header: String? = null,
    val options: List<QuestionOption> = emptyList(),
    val multiSelect: Boolean? = null,
)

@Serializable
data class QuestionOption(val label: String, val description: String? = null)

@Serializable
data class QuestionRequest(val questions: List<QuestionItem> = emptyList())

/** The answer batch a user-questions waterfall returns. */
@Serializable
data class QuestionAnswer(val answers: List<QuestionAnswerItem> = emptyList())

@Serializable
data class QuestionAnswerItem(
    val id: String,
    val selected: List<String> = emptyList(),
    val custom: String? = null,
)

/**
 * Add one pending Host call, replacing any card for the same call.
 *
 * The Host replays every unanswered waterfall to a client that connects, and this
 * client re-opens `$events` on every transport generation, every foreground and
 * every Refresh -- so the same question would otherwise be put on screen again
 * and again, each copy answerable.
 */
internal fun pendingAfter(
    existing: List<PendingInteraction>,
    incoming: PendingInteraction,
): List<PendingInteraction> = existing.filterNot { it.eventId == incoming.eventId } + incoming

/**
 * Drop the cards the Host did not hand back when this client reconnected.
 *
 * A waterfall that was answered on another client while this one was away is
 * settled for good: the Host replays only what is *still* unanswered, and it
 * never replays the `cancel` that retired it. A card left on screen is then
 * worse than no card -- it looks answerable and its Submit does nothing.
 */
internal fun pendingAfterReplay(
    existing: List<PendingInteraction>,
    replayed: Set<String>,
): List<PendingInteraction> = existing.filter { it.eventId in replayed }

data class PendingInteraction(
    val sessionId: String,
    val eventId: String,
    val kind: String,
    val toolName: String?,
    val callId: String?,
    val reason: String?,
    /** Answer values this presentation offers, in display order. */
    val choices: List<Choice>,
    /** Populated for a user-questions request. */
    val questions: List<QuestionItem> = emptyList(),
) {
    data class Choice(val label: String, val value: String)

    companion object {
        /** Approval decisions the Host accepts, per the approval client contract. */
        private val APPROVAL_CHOICES = listOf(
            Choice("Allow once", "allowed-once"),
            Choice("Reject", "rejected"),
        )

        /** Build one from a decoded waterfall, or null when unsupported. */
        fun from(event: HostEvent.Waterfall): PendingInteraction? {
            val request = event.request
            fun field(name: String): String? = (request[name] as? JsonPrimitive)?.contentOrNull

            return when (event.event) {
                "approval/request" -> PendingInteraction(
                    sessionId = event.agentId,
                    eventId = event.eventId,
                    kind = "approval",
                    toolName = field("toolName"),
                    callId = field("callId"),
                    reason = field("reason"),
                    choices = APPROVAL_CHOICES,
                )
                // Questions and plan reviews arrive on their own event: the
                // answer is a structured batch keyed by question id, not a
                // single decision string.
                "user-questions/request" -> {
                    // Decode the whole request: it IS the QuestionRequest. Feeding
                    // its `questions` array to that serializer fails, because the
                    // serializer expects the object that contains the field.
                    val questions = runCatching {
                        DshWire.json.decodeFromJsonElement(QuestionRequest.serializer(), request).questions
                    }.getOrDefault(emptyList())
                    if (questions.isEmpty()) null else PendingInteraction(
                        sessionId = event.agentId,
                        eventId = event.eventId,
                        kind = if (questions.size == 1 && questions[0].detail != null &&
                            questions[0].options.size <= 2 && questions[0].multiSelect != true
                        ) "plan-review" else "question",
                        toolName = null,
                        callId = null,
                        reason = null,
                        choices = emptyList(),
                        questions = questions,
                    )
                }
                else -> null
            }
        }
    }
}

/**
 * Keep a long-lived stream subscribed, whatever ended it.
 *
 * `retry` and `retryWhen` only see failures, and a socket teardown reaches these
 * streams as a plain completion. Nothing re-subscribed, so the banner still said
 * connected while the stream was gone -- and for the forwarded-event stream that
 * is not cosmetic: the Host replays a pending question only to a client that is
 * listening at that moment, so an unsubscribed client never learns an agent is
 * waiting, and the agent waits for an answer nobody can give.
 *
 * `onCompletion` turns a *clean* end into an `UpstreamEnded` failure, which
 * `retryWhen` does see; a real failure is retried on its own cause. Verified by
 * `StreamResubscribeTest`, which is what showed the plain `retry` version of this
 * fix does nothing at all for a clean end.
 */
/**
 * How long a request may take before the row stops claiming it is going fine.
 *
 * A LAN answers in milliseconds; a second is already unusual. Three is where a
 * reader starts wondering, and saying "slow" then is honest in a way that
 * "sending…" is not.
 */
private const val SLOW_REQUEST_MS = 3_000L


/**
 * How long to wait for the Host's replay of unanswered waterfalls.
 *
 * They arrive in one batch straight after `ready`, so this only has to cover a
 * round trip on a LAN while leaving no card on screen that has been answered.
 */
private const val PENDING_AFTER_REPLAY_MS = 2_000L

/**
 * How many delivered figures the transcript keeps in memory.
 *
 * A figure is read whole to be drawn, and a session that delivers a gallery can
 * deliver a dozen of them; keeping every one would grow the app's heap with the
 * length of a conversation. Twelve is more figures than fit on a phone screen at
 * once, and an evicted one costs a re-read through the preview sheet rather than
 * anything the reader loses.
 */
private const val MAX_FIGURES = 12

internal fun <T> Flow<T>.resubscribe(
    delayMillis: Long,
    onEnd: (Throwable?) -> Unit = {},
): Flow<T> = onCompletion { cause ->
    if (cause == null) throw UpstreamEnded()
}.retryWhen { cause, _ ->
    onEnd(cause)
    delay(delayMillis)
    true
}

/** A stream that finished cleanly, so [resubscribe] can retry it. */
internal class UpstreamEnded : RuntimeException("stream closed")

/**
 * The running flag for the open conversation, taken from a list just read.
 *
 * `api-session/status` is the live source and normally the only one needed, but
 * it is an *emit*: the Host pushes it once, on a change, and never replays it. A
 * turn that ends while this client is not listening -- screen off, a lift, a
 * router that blipped, a doze the socket did not survive -- therefore leaves the
 * open conversation claiming a turn that is over, and the composer offering Stop
 * for nothing. `session/list` carries `running` per row, it is read rather than
 * streamed, and `resync` already re-reads it on every new socket generation, so
 * the repair is that read -- adopted here instead of being applied to the drawer
 * alone.
 *
 * A read is a *baseline*, though, and it is older than the moment it lands: a
 * turn that ends while the response is in flight is not in it. [since] is that
 * guard -- the statuses seen while this read was outstanding, which outrank it.
 * The reference client keeps the same list (`recordMutation`/`listMutations` in
 * `dsh-api-session-controller`'s client, replayed over the baseline) because
 * without it the repair itself re-creates the bug it exists to fix, in a narrower
 * window.
 *
 * `fallback` is the conversation's own flag, and it stands whenever the list says
 * nothing about this session: there is no row to contradict it, and absence is
 * not evidence of "not running". A session this client just created is the case
 * that matters -- it runs while its first turn does, and the list read that
 * follows may not have reached it yet.
 *
 * Pure, so the rules it encodes are pinned by a test rather than by remembering
 * them: a read repairs what a missed emit left behind, a delta that arrived while
 * the read was out is not undone by it, and a silent list never invents a `false`.
 */
internal fun runningFromList(
    sessionId: String,
    sessions: List<SessionSummary>,
    fallback: Boolean,
    /** Statuses seen while this read was in flight, newest last; these win. */
    since: List<Boolean> = emptyList(),
): Boolean = since.lastOrNull()
    ?: sessions.firstOrNull { it.sessionId == sessionId }?.running
    ?: fallback

/**
 * The unread set after one running-state change.
 *
 * A turn that stops in a session the reader is not looking at finished something
 * they have not seen, which is what marks it unread; opening the session clears the
 * mark. A turn that starts is busy again, so it is not "finished and unseen".
 *
 * Pure so the transitions can be tested: the Host reports running state but nothing
 * about read state, so this rule is the whole definition of unread in the client.
 */
internal fun unreadAfter(
    unread: Set<String>,
    sessionId: String,
    running: Boolean,
    opened: String?,
): Set<String> = when {
    running -> unread - sessionId
    sessionId != opened -> unread + sessionId
    else -> unread
}

/**
 * The card header for a notice: the plugin's short name, or the source kind.
 *
 * `source.plugin` is a package path for built-ins (`tool-jobs`) but a scope path
 * for others (`@deepseek-ai/dsh-system-prompt`); the trailing segment is the part
 * a reader recognises. Kinds that are not plugin notices fall back to the kind
 * itself with its dashes opened up -- `agent-message` reads as "agent message".
 */
private fun noticeLabel(plugin: String?, kind: String?): String {
    val name = plugin?.substringAfterLast('/')?.removePrefix("@")?.removePrefix("dsh-")
    if (!name.isNullOrBlank()) return name
    return kind?.replace('-', ' ')?.takeIf { it.isNotBlank() } ?: "notice"
}

sealed interface TranscriptItem {
    val key: String

    /**
     * A message from the reader, with whatever files or images it carried.
     *
     * [attachments] is empty for ordinary prose. It is not decoration: a message
     * whose content was only an attachment has no text at all, and before this
     * the row was either an empty bubble or -- worse -- nothing.
     */
    data class User(
        override val key: String,
        val text: String,
        val attachments: List<MessageAttachment> = emptyList(),
    ) : TranscriptItem

    /**
     * A message this client sent that the Host has not logged yet.
     *
     * The web client paints a submission the moment it is sent and keeps
     * painting it until durable material with the same prompt identity appears.
     * This client painted nothing: a steer lived only in the queue dock until
     * the Host folded it into a turn -- minutes, on a long tool call -- and if
     * the Host let the message go it never appeared anywhere at all, which is
     * exactly what "the steered message vanished" looked like.
     *
     * [rpcId] is the identity the Host echoes back on both the prompt's
     * `source.rpcId` and its inbox row, so the echo can be retired by the
     * message it becomes rather than by a timer.
     */
    data class Pending(
        override val key: String,
        val rpcId: String,
        val text: String,
        /** The Host's inbox has listed it: proof the prompt was admitted. */
        val admitted: Boolean = false,
        /**
         * The seq of the frame that admitted it.
         *
         * It dates the row, which is what lets a snapshot be judged: a window
         * that still reaches back past this seq would contain the message had it
         * been logged, so its absence is proof it was thrown away; a window that
         * starts after it cannot tell the two apart.
         */
        val admittedSeq: Long? = null,
        /**
         * Something worth saying while the send is still being tried.
         *
         * Not a failure: a message on a weak link is retried rather than given
         * up on, and "sending…" alone cannot be told from a client that has
         * quietly stopped.
         */
        val note: String? = null,
        /** Set once the send is over and did not land, with the reason. */
        val failure: String? = null,
        /**
         * The files and images the message carries.
         *
         * Known here from the outbox entry, which is the only place they exist
         * until the Host logs the message: the bubble shows what was sent, not
         * what it can prove was sent.
         */
        val attachments: List<MessageAttachment> = emptyList(),
    ) : TranscriptItem {
        /** Whether there is still a chance this message reaches the agent. */
        val waiting: Boolean get() = failure == null

        companion object {
            fun keyOf(rpcId: String) = "pending:$rpcId"

            /** What a message the Host let go says for itself. */
            const val DROPPED = "not delivered — it left the queue before a turn read it"

            /**
             * What a message is when the evidence has aged out.
             *
             * A reconnect only re-reads the newest window of the log, so a
             * message delivered while this client was away can be out of sight.
             * Claiming either way would be a guess; this says exactly what is
             * known -- the Host is not holding it any more.
             */
            const val UNCONFIRMED = "sent — the Host no longer lists it"
        }
    }

    data class Assistant(override val key: String, val text: String, val streaming: Boolean) : TranscriptItem
    data class Activity(override val key: String, val label: String, val detail: String?) : TranscriptItem

    /**
     * One tool invocation with its outcome, kept as a single row.
     *
     * The Host emits `tool/call` and `tool/result` as separate events correlated
     * by `callId`; rendering them as two unrelated lines makes a long tool-heavy
     * turn unreadable, so the reducer folds the result into the call it answers.
     */
    data class ToolCall(
        override val key: String,
        val callId: String?,
        val name: String,
        val arguments: kotlinx.serialization.json.JsonObject?,
        val rawArguments: String?,
        val result: String?,
        /**
         * Whether the call has been answered. A null result means "no output",
         * which is different from "no result yet": keying status off a nullable
         * result left completed calls showing as running forever.
         */
        val status: Status,
    ) : TranscriptItem {
        enum class Status { RUNNING, DONE, FAILED }

        fun callIdOrNull(): String? = callId
    }

    /**
     * One turn's cost, placed after the turn it describes.
     *
     * A row rather than something the renderer derives: the first attempt looked
     * the turn up from the row key while drawing, which needed the row to be the
     * conversation's last and put the figure in the wrong place besides. The
     * reducer knows when a turn ends and what it cost, so it says so once.
     */
    data class Usage(
        override val key: String,
        val usage: TokenUsage,
        val turn: Int,
    ) : TranscriptItem

    /**
     * A harness notice, shown as a card in the tool-call style.
     *
     * Background jobs arrive as plugin-sourced user messages; rendering them as
     * chat text made the harness look like the human.
     */
    data class Notice(
        override val key: String,
        val label: String,
        val plugin: String?,
        /**
         * The subagent that sent this, when it came from one.
         *
         * A relayed message and a settle notice both name their sender, and which
         * subagent spoke is the whole point of showing the card.
         */
        val sender: String?,
        val body: String?,
    ) : TranscriptItem

    /** The model's plan, as the newest `todo/write` in the window left it. */
    data class Todo(
        override val key: String,
        val todos: List<EventPayload.Todo>,
    ) : TranscriptItem

    /**
     * Files a turn declared as its output.
     *
     * [workspaceRoot] is carried down from the session's Workspace so a relative
     * path can be resolved for the preview; the Host reads an absolute path or
     * one relative to that root, and nothing else.
     */
    data class Deliverables(
        override val key: String,
        val files: List<EventPayload.DeliveredFile>,
        val workspaceRoot: String?,
    ) : TranscriptItem

    data class ToolResultRow(
        override val key: String,
        val toolCallId: String?,
        val text: String?,
        val failed: Boolean,
    ) : TranscriptItem
    data class Note(override val key: String, val text: String) : TranscriptItem
}

/**
 * What the preview sheet is showing for one file.
 *
 * A failed read is a first-class outcome, not an exception: a path the Host
 * cannot resolve is a normal answer, and the sheet says so instead of leaving the
 * tap with no visible effect.
 */
sealed interface FilePreview {
    val path: String

    /**
     * The lines the reference pointed at (`report.md#L24-L30`), when it named
     * any.
     *
     * Shown, not scrolled to: the sheet previews text the Host pages, and a
     * scroll offset computed from an assumed line height would land somewhere
     * plausible and wrong. Saying which lines were meant is the honest half of
     * the anchor.
     */
    val lines: IntRange?

    /**
     * UTF-8 text. A Markdown document is laid out the way a transcript message
     * is; anything else is shown as the source it is.
     *
     * [truncated] is the Host saying it stopped at its page cap rather than at
     * the end of the file. The sheet marks it, because a cut page with no
     * marker reads exactly like a complete document.
     */
    data class Text(
        override val path: String,
        val body: String,
        val truncated: Boolean = false,
        override val lines: IntRange? = null,
    ) : FilePreview

    /**
     * An image, decoded from the Host's raw bytes.
     *
     * `mime` decides whether it can be drawn; a file that is neither text nor a
     * known image ends up here with a null `mime` and the sheet reports its size
     * instead of pretending to render it.
     */
    data class Bitmap(
        override val path: String,
        val bytes: ByteArray,
        val mime: String?,
        val totalBytes: Long?,
        override val lines: IntRange? = null,
    ) : FilePreview {
        override fun equals(other: Any?) = this === other
        override fun hashCode() = System.identityHashCode(this)
    }

    /** The read failed; [reason] is written for a reader, not a developer. */
    data class Failed(
        override val path: String,
        val reason: String,
        override val lines: IntRange? = null,
    ) : FilePreview
}

/**
 * A figure a reply referred to, as far as this client has got with it.
 *
 * Kept apart from [FilePreview] because it answers a different question: the
 * sheet is open or it is not, while a figure is drawn *in* the transcript, so
 * several are in flight at once and each has to say what it is doing on its own.
 */
sealed interface FigureState {
    data object Loading : FigureState

    /**
     * The file's bytes, with the image type when they are one this build can
     * draw. A null [mime] is a real answer -- the reference named something that
     * is not an image -- and the row falls back to a tappable name.
     */
    data class Ready(val bytes: ByteArray, val mime: String?) : FigureState {
        override fun equals(other: Any?) = this === other
        override fun hashCode() = System.identityHashCode(this)
    }

    data class Failed(val reason: String) : FigureState
}

data class Conversation(
    val sessionId: String,
    val title: String = "",
    val items: List<TranscriptItem> = emptyList(),
    /** Highest durable seq folded into [items]. */
    val lastSeq: Long = 0,
    /** Snapshot cursor of the newest follow window; bounds earlier paging. */
    val throughSeq: Long = 0,
    val hasMore: Boolean = false,
    val running: Boolean = false,
    /** Live assistant text for the attempt in flight. */
    val liveText: String = "",
    /**
     * The session's working directory, used to resolve a deliverable the model
     * named relatively. The Host resolves reads against this root, so a preview
     * has to resolve them the same way.
     */
    val workspaceRoot: String? = null,
    val error: String? = null,
)

/**
 * Sessions grouped the way the desktop sidebar groups them.
 *
 * `session/list` carries no workspace or archive fields — the desktop derives
 * both from `cwd` plus client-side state — so the same derivation happens here:
 * ordinary sessions (a subagent's own session is a child, not a row), a blank
 * session only while it is the current one, grouped by directory and ordered
 * newest-first with the id as tiebreak.
 */
data class SessionGroup(
    val key: String,
    val label: String,
    val path: String?,
    val sessions: List<SessionSummary>,
    val expanded: Boolean,
    /**
     * The Host Workspace this group came from, when it came from one.
     *
     * A new session is created against a workspace id rather than a path: the
     * Host refuses `workspaceId` and `cwd` together, and only the workspace route
     * makes the session a member of the group it was created from.
     */
    val workspaceId: String? = null,
) {
    val newestAt: Long get() = sessions.maxOfOrNull { it.updatedAt } ?: 0L
    companion object {
        fun labelOf(cwd: String?): String {
            val path = cwd?.trimEnd('/') ?: return ""
            if (path.isEmpty()) return ""
            return path.substringAfterLast('/').ifEmpty { path }
        }

        /**
         * Build groups from the Host's own Workspace list.
         *
         * Membership and order come from `WorkspaceView.sessionIds`; sessions the
         * Host has not placed in any Workspace land in a trailing "other" group
         * rather than disappearing. Archive membership is the Host's set, which
         * is what makes the choice visible on every client.
         */
        fun fromWorkspaces(
            sessions: List<SessionSummary>,
            workspaces: List<WorkspaceView>,
            currentId: String?,
            archived: Set<String>,
            collapsed: Set<String>,
            showArchived: Boolean,
        ): List<SessionGroup> {
            val byId = sessions.associateBy { it.sessionId }
            fun visible(session: SessionSummary?): Boolean =
                session != null &&
                    session.origin != "subagent" &&
                    (showArchived || !archived.contains(session.sessionId)) &&
                    (!session.blank || session.sessionId == currentId)

            val groups = mutableListOf<SessionGroup>()
            val accounted = mutableSetOf<String>()
            for (workspace in workspaces) {
                val members = workspace.sessionIds.mapNotNull { byId[it] }.filter(::visible)
                workspace.sessionIds.forEach { accounted += it }
                groups += SessionGroup(
                    key = workspace.workspaceId,
                    label = workspace.title.ifEmpty { labelOf(workspace.path) },
                    path = workspace.path,
                    sessions = members,
                    expanded = !collapsed.contains(workspace.workspaceId),
                    workspaceId = workspace.workspaceId,
                )
            }
            val stray = sessions.filter { it.sessionId !in accounted && visible(it) }
                .sortedWith(compareByDescending<SessionSummary> { it.updatedAt }.thenBy { it.sessionId })
            if (stray.isNotEmpty()) {
                groups += SessionGroup(
                    key = "·other",
                    label = "Other",
                    path = null,
                    sessions = stray,
                    expanded = !collapsed.contains("·other"),
                )
            }
            // Empty Workspaces stay listed: the desktop shows them too, and they
            // are where a new session would go.
            return groups
        }
    }
}

/**
 * Everything the app shows about the Host, and how it stays true.
 *
 * These fields are mirrors: each is either read at a moment this client chooses
 * or streamed as a delta, and none of them may assume the connection that
 * delivered it still exists. [docs/reconnect.md] is the rulebook -- which mirror
 * comes from which stream, what a snapshot means, and which test pins each rule
 * -- because the same bug was fixed four times, once per stream, before the
 * pattern was recognised.
 */
data class AppState(
    val endpoint: DshEndpoint? = null,
    val connected: Boolean = false,
    /**
     * Whether a client exists at all.
     *
     * Distinct from [connected] on purpose: a socket that is down while a client
     * is retrying is a different thing from an app with nothing to connect to,
     * and the header's light shows those as amber and red.
     */
    val attached: Boolean = false,
    val sessions: List<SessionSummary> = emptyList(),
    val conversation: Conversation? = null,
    val log: List<String> = emptyList(),
    /** Last session-list failure, surfaced in the drawer. */
    val sessionsError: String? = null,
    /** Bytes of the last session/list body, decompressed; a cheap sanity check. */
    val sessionsBytes: Int = 0,
    /** Host calls blocked on this client, newest last. */
    val pending: List<PendingInteraction> = emptyList(),
    /** Workspaces as the Host defines them, with canonical membership and order. */
    val workspaces: List<WorkspaceView> = emptyList(),
    /** The Host's archive set; shared by every client. */
    val archived: Set<String> = emptySet(),
    /** Group keys (cwd) the user collapsed. */
    val collapsed: Set<String> = emptySet(),
    val showArchived: Boolean = false,
    /** Whether the drawer's transport-log panel is shown. Off by default. */
    val showLog: Boolean = false,
    /**
     * Whether the Host has stated which sessions are archived.
     *
     * `session/list` and `workspace/follow` are separate calls and the list usually
     * wins the race by a second or so, so for that window the archive set is empty
     * and every archived session looks live. The drawer therefore waits for this
     * before drawing a list: showing 75 sessions and then filtering down to 38 is
     * worse than showing a loading line for a second.
     */
    val archivedKnown: Boolean = false,
    /**
     * Sessions that finished a turn the reader has not looked at yet.
     *
     * The Host reports `running` but nothing about read state, and `updatedAt`
     * tracks only the reader's own prompts, so "unread" is maintained here: a
     * session entering the set when its turn ends while it is not on screen, and
     * leaving it when the reader opens it.
     */
    val unread: Set<String> = emptySet(),
    /**
     * Set when the workspace stream has stopped without ever delivering a baseline.
     *
     * A slow stream is not a failed one, so the drawer waits for the baseline rather
     * than for a timer; this is what releases it if the stream is genuinely gone.
     */
    val workspaceFailed: Boolean = false,
    /**
     * Usage, context pressure and session totals per session.
     *
     * Filled from the `session/control` baseline and its projection frames, and
     * seeded from each session summary on a list refresh so the numbers are there
     * before the stream has spoken. Keyed by session because the control stream is
     * Host-wide, not per-session.
     */
    val metrics: Map<String, Metrics> = emptyMap(),
    /** Pending queue per session, as the Host reports it. */
    val queues: Map<String, List<QueuedItem>> = emptyMap(),
    /**
     * Usage accumulated for the turn that is still open, keyed by turn number.
     *
     * A turn has several assistant messages, each carrying its own `usage`, and
     * the Host projects session totals rather than turns -- so the turn's cost is
     * their sum, gathered here and turned into a [TranscriptItem.Usage] row when
     * `turn/end` arrives. Only the open turn is kept: a finished turn's figures
     * live on its row.
     */
    /**
     * Background jobs the Host reports, per session.
     *
     * Whole lists, per session, like the queues: the Host sends what a session's
     * job registry holds, so an empty list is the removal.
     */
    val jobs: Map<String, List<HostJob>> = emptyMap(),
    /**
     * Messages this client has taken responsibility for delivering.
     *
     * Persisted, and the reason a send is no longer a single attempt: see
     * [OutboxEntry]. A row in the transcript is this entry *shown*; the entry
     * itself is what survives a failed attempt and an app the system killed.
     */
    val outbox: List<OutboxEntry> = emptyList(),
    /**
     * Files the reader picked for the open conversation, before they are sent.
     *
     * Kept per Session rather than per conversation object, because an upload
     * outlives the screen it was started from: switching sessions while a photo
     * uploads must not paint that photo in the other session's composer, and it
     * must not be sent there either. The composer filters by the conversation it
     * is drawing.
     */
    val attachments: List<DraftAttachment> = emptyList(),
    /**
     * Why the last pick or send could not go through.
     *
     * A file that failed to upload says so on its own chip; this is for the
     * failures that have no chip -- a picker that could not be read, a file past
     * the size cap, a prompt with no text and no attachment. Shown under the
     * composer and cleared by the next pick or send, so it cannot outlive the
     * action that caused it.
     */
    val attachmentError: String? = null,
    /**
     * The fold's own memory for the open conversation.
     *
     * It has to live here, not in the loop that folds: the inbox mirror is a
     * *delta* state -- an insert spliced at position 1 only lands if the frame
     * before it put something at position 0 -- so a fold rebuilt from scratch on
     * every frame silently rejects every splice that is not the first one. That
     * is exactly what happened: the second message a client sent was never
     * admitted, so its row could never be given up on. Null means "no
     * conversation folded yet"; it is cleared wherever the conversation is
     * replaced, because turn numbers and message ids restart per session.
     */
    val fold: TranscriptFold? = null,
    /** Slash commands the Host offers for the open conversation. */
    val commands: List<CommandInfo> = emptyList(),
    /**
     * A message being edited in the composer, or null when composing a new one.
     *
     * Editing reuses the composer rather than growing an input inside the queue
     * row: on a phone the real keyboard is the largest text surface available, and
     * a 30-character-tall row is the wrong place to rewrite a paragraph.
     */
    val editingQueued: QueuedItem? = null,
    /** Last queue failure, shown on the dock rather than swallowed. */
    val queueError: String? = null,
    /** Routable models, loaded when the picker first opens. */
    val catalog: ModelCatalog? = null,
    /** Provider/model/effort currently in force for the open conversation. */
    val selection: ModelSelection? = null,
    /**
     * The deliverable the preview sheet is showing.
     *
     * Null means no sheet. A [Conversation] is not the right home for this: the
     * sheet is a property of the reader's attention, not of the transcript, and
     * it must survive a transcript re-snapshot without reopening.
     */
    val preview: FilePreview? = null,
    /** Path whose read is in flight, so the sheet can show that rather than a blank. */
    val previewLoading: String? = null,
    /**
     * Figures a reply delivered, by the absolute path they resolved to.
     *
     * The transcript draws them where they were written, so this is what makes
     * a reply's figures visible without opening anything -- and the key is the
     * resolved path because the same figure referenced from two places is one
     * read.
     */
    val figures: Map<String, FigureState> = emptyMap(),
) {
    /**
     * Sessions the drawer actually shows.
     *
     * Subagent sessions are children of a parent row and never appear on their
     * own, so counting them made the total disagree with the list — 56 counted
     * against 33 shown. The grouping below applies the same predicate.
     */
    val visibleSessions: List<SessionSummary>
        get() = sessions.filter { session ->
            session.origin != "subagent" &&
                (showArchived || !archived.contains(session.sessionId)) &&
                (!session.blank || session.sessionId == conversation?.sessionId)
        }

    /**
     * Sessions grouped and ordered for the drawer.
     *
     * Empty until the archive set is known, so the first frame cannot show a list
     * that is about to lose a third of its rows.
     */
    val groups: List<SessionGroup>
        get() = if (!archivedKnown) {
            emptyList()
        } else {
            SessionGroup.fromWorkspaces(
                sessions, workspaces, conversation?.sessionId, archived, collapsed, showArchived,
            )
        }
}

/**
 * Owns the client, the session list, and one live conversation.
 *
 * A reconnect deliberately does *not* try to resume silently: the follow stream
 * is reopened and its opening snapshot is merged by seq, which is what makes the
 * client cheap (a 50 KiB snapshot) rather than a full repaint of history.
 */
private const val TAG = "DshNative"

/**
 * Per-device session view state (archive + collapsed groups).
 *
 * `session/list` has no archive field: the desktop keeps its own set in browser
 * storage, so this client keeps its own here. The two do not see each other's
 * choices; sharing them would need server-side state in a plugin.
 */
private class SessionViewStore(context: android.content.Context) {
    private val prefs = context.getSharedPreferences("dsh_session_view", android.content.Context.MODE_PRIVATE)

    fun collapsed(): Set<String> = prefs.getStringSet("collapsed", emptySet()) ?: emptySet()
    fun showArchived(): Boolean = prefs.getBoolean("showArchived", false)
    fun showLog(): Boolean = prefs.getBoolean("showLog", false)
    fun unread(): Set<String> = prefs.getStringSet("unread", emptySet()) ?: emptySet()
    fun outbox(): String? = prefs.getString("outbox", null)

    fun saveCollapsed(value: Set<String>) = prefs.edit().putStringSet("collapsed", value).apply()
    fun saveShowArchived(value: Boolean) = prefs.edit().putBoolean("showArchived", value).apply()
    fun saveShowLog(value: Boolean) = prefs.edit().putBoolean("showLog", value).apply()
    fun saveUnread(value: Set<String>) = prefs.edit().putStringSet("unread", value).apply()
    fun saveOutbox(value: String) = prefs.edit().putString("outbox", value).apply()
}

/**
 * Adopt one `session/control` baseline.
 *
 * A baseline is a *snapshot*: it carries an entry for every session, empty when
 * nothing is pending. The queue therefore **replaces** the map. Merging instead --
 * which is what this did -- left a stale row behind for good: a steer the Host
 * claimed while this client's socket was down kept showing in the dock after
 * every reconnect, still claiming a message was waiting.
 *
 * The metrics stay a merge: those are numbers, and a stale number reads as a
 * number, while a stale queue row is a claim about work in flight.
 *
 * The queue itself now comes out of the session's own `inbox` projection. 0.1.7
 * dropped the `queues` map the baseline used to carry beside the projections, so
 * a client that kept reading it drew an empty dock while the Host held messages.
 */
internal fun AppState.withControlBaseline(snapshot: JsonObject): AppState {
    val metrics = mutableMapOf<String, Metrics>()
    val queues = mutableMapOf<String, List<QueuedItem>>()
    (snapshot["projections"] as? JsonObject)?.forEach { (sessionId, projection) ->
        val bag = (projection as? JsonObject)?.get("values") as? JsonObject
        val parsed = runCatching {
            DshWire.json.decodeFromJsonElement(ProjectionValues.serializer(), bag ?: JsonObject(emptyMap()))
        }.getOrNull()
        Metrics.from(parsed).takeUnless { it.isEmpty }?.let { metrics[sessionId] = it }
        val pending = inboxProjection(bag?.get("inbox")).queueRows()
        if (pending.isNotEmpty()) queues[sessionId] = pending
    }
    return copy(metrics = this.metrics + metrics, queues = queues)
}

/**
 * Fold one `session/control` frame into the per-session state it carries.
 *
 * Two frame kinds since 0.1.7: a `baseline` (every session's projection bag) and
 * a `projection` (one key of one session, replaced). The `queue` and `jobs` frames
 * of 0.1.5 are gone -- the queue is a projection, and the roster has its own
 * stream -- so what is left here is a snapshot and a patch, which is why this is
 * one function and not a `when` over five shapes.
 */
internal fun AppState.withControlFrame(frame: JsonElement): AppState {
    val obj = frame as? JsonObject ?: return this
    return when (obj["type"]?.jsonPrimitive?.contentOrNull) {
        "baseline" -> (obj["value"] as? JsonObject)?.let { withControlBaseline(it) } ?: this
        "projection" -> withProjectionFrame(obj)
        else -> this
    }
}

/**
 * One projection frame: the session's queue when the key is `inbox`, its numbers
 * when it is one of the usage keys.
 *
 * The frame is that key's whole value, so it replaces what is known for it rather
 * than merging -- which is the same rule the baseline follows, one key at a time.
 */
private fun AppState.withProjectionFrame(frame: JsonObject): AppState {
    val sessionId = frame["sessionId"]?.jsonPrimitive?.contentOrNull ?: return this
    val key = frame["key"]?.jsonPrimitive?.contentOrNull ?: return this
    val value = frame["value"] ?: JsonNull
    if (key == "inbox") {
        val pending = inboxProjection(value).queueRows()
        return copy(queues = if (pending.isEmpty()) queues - sessionId else queues + (sessionId to pending))
    }
    val parsed = runCatching {
        DshWire.json.decodeFromJsonElement(
            ProjectionValues.serializer(),
            buildJsonObject { put(key, value) },
        )
    }.getOrNull() ?: return this
    val incoming = Metrics.from(parsed)
    if (incoming.isEmpty) return this
    // One key per frame, so merge into what is already known rather than
    // replacing: usage and pressure arrive separately.
    val existing = metrics[sessionId] ?: Metrics()
    return copy(
        metrics = metrics + (sessionId to Metrics(
            usage = incoming.usage ?: existing.usage,
            pressure = incoming.pressure ?: existing.pressure,
            breakdown = incoming.breakdown ?: existing.breakdown,
            stats = incoming.stats ?: existing.stats,
        )),
    )
}

/**
 * Adopt one `job/list` frame: the whole roster one session can see.
 *
 * Whole-set replacement, like the control baseline: an empty frame is the
 * removal, because there is no per-job delta to apply. A roster is keyed by the
 * session the stream was opened for, so a frame that arrives after the reader has
 * moved to another session cannot be filed under the wrong one.
 */
internal fun AppState.withJobRows(sessionId: String, frame: JsonElement): AppState {
    val rows = JobCodec.parseFrame(frame) ?: return this
    return copy(jobs = if (rows.isEmpty()) jobs - sessionId else jobs + (sessionId to rows))
}

/**
 * Apply one session-list delta.
 *
 * Everything here is a patch to a row that already exists: a delta carries no
 * title, no workspace and -- the one that mattered -- no `blank` flag. Two of
 * them are nevertheless proof that a session is being used: a message from a
 * person, and a turn starting. Treating them as proof is what makes a session
 * created and used on another client visible here; without it the row sat in the
 * list, blank, hidden by the drawer's own rule, for good.
 *
 * A delta outranks the list here: it is pushed on the change itself, and a row
 * read moments earlier may predate the turn it describes. The list's own value is
 * adopted where it is *read*, in `refreshSessions`, which is what repairs a delta
 * that was missed altogether -- see [runningFromList].
 */
internal fun AppState.withSessionDelta(delta: SessionDelta): AppState = when (delta) {
    is SessionDelta.Running -> copy(
        conversation = conversation?.let { open ->
            if (open.sessionId == delta.sessionId) open.copy(running = delta.running) else open
        },
        sessions = sessions.map { summary ->
            if (summary.sessionId == delta.sessionId) {
                summary.copy(running = delta.running, blank = false)
            } else {
                summary
            }
        },
    )
    is SessionDelta.Activity -> copy(
        sessions = sessions.map { summary ->
            if (summary.sessionId == delta.sessionId) {
                summary.copy(updatedAt = delta.updatedAt, blank = false)
            } else {
                summary
            }
        },
    )
    is SessionDelta.Added -> copy(
        sessions = if (sessions.any { it.sessionId == delta.session.sessionId }) {
            sessions.map { if (it.sessionId == delta.session.sessionId) delta.session else it }
        } else {
            sessions + delta.session
        },
    )
    is SessionDelta.Removed -> copy(sessions = sessions.filterNot { it.sessionId == delta.sessionId })
}

/**
 * Fold one decoded follow frame into the transcript, carrying the fold's memory.
 *
 * The memory is the point: the inbox mirror is delta state, so a fold rebuilt
 * from scratch rejects every splice that is not at index 0. The fold's own copy
 * of the conversation is rebased on the live one first, because paging and the
 * running flag write to that copy from outside the fold.
 */
fun AppState.folded(frame: FollowFrame): AppState {
    val live = conversation ?: return this
    val memory = (fold ?: TranscriptFold(live)).copy(conversation = live)
    return withFolded(live.sessionId, foldFollowFrame(memory, frame))
}

/**
 * Adopt one folded frame into the app state.
 *
 * Only assignment: `MutableStateFlow.update` may re-run its lambda when another
 * writer wins the race, so everything that must happen exactly once -- the fold
 * itself, which applies deltas to the inbox mirror -- has already happened by
 * the time this runs. Applying this twice is the same as applying it once, which
 * is the property the old code lacked.
 */
internal fun AppState.withFolded(sessionId: String, folded: TranscriptFold): AppState {
    val live = conversation ?: return this
    if (live.sessionId != sessionId) return this
    return copy(
        // `running` stays whatever `api-session/status` last said: the fold
        // carries the value it read, which is older than the flag the composer
        // is drawn from.
        conversation = folded.conversation.copy(running = live.running),
        fold = folded,
    )
}

/**
 * The seq a row key carries, or null when it carries none.
 *
 * Every key ends with the seq: `seq-42` for an event with no turn, `turn:3:42`
 * and `usage:3:42` for one that has a turn. Reading only the `seq-` form made
 * every turn-keyed row sort to the end of the transcript, which stacked the
 * reader's own messages at the top and buried the replies -- a reordering that
 * looked like messages had been swallowed. Pure, so the format is pinned by a
 * test rather than by remembering.
 */
internal fun seqOfKey(key: String): Long? =
    key.substringAfterLast(':').removePrefix("seq-").toLongOrNull()

class AppStateHolder(private val scope: CoroutineScope, context: android.content.Context? = null) {
    private val viewStore = context?.let(::SessionViewStore)
    private val _state = MutableStateFlow(
        AppState(
            collapsed = viewStore?.collapsed() ?: emptySet(),
            // Archived sessions are hidden unless asked for; the switch lives in
            // settings and this is its default, not its remembered value.
            showArchived = false,
            // The transport log is off by default: it is a debugging aid, and it
            // pushes the session list up the drawer whenever it is on.
            showLog = viewStore?.showLog() ?: false,
            // Unread survives a restart: a turn that finished while the app was
            // closed is still something the reader has not seen, and the Host does
            // not track read state for us.
            unread = viewStore?.unread() ?: emptySet(),
            // Unsent messages outlive the process: a phone in a pocket gets its
            // app killed, and words the reader typed should not go with it.
            outbox = OutboxCodec.decode(viewStore?.outbox()),
        ),
    )
    val state: StateFlow<AppState> = _state.asStateFlow()

    fun toggleGroup(key: String) {
        _state.update { current ->
            val next = if (current.collapsed.contains(key)) current.collapsed - key else current.collapsed + key
            viewStore?.saveCollapsed(next)
            current.copy(collapsed = next)
        }
    }

    fun setShowArchived(value: Boolean) {
        viewStore?.saveShowArchived(value)
        _state.update { it.copy(showArchived = value) }
    }

    fun setShowLog(value: Boolean) {
        viewStore?.saveShowLog(value)
        _state.update { it.copy(showLog = value) }
    }

    private var client: DshClient? = null

    /** Publish whether a client exists, for the header's light. */
    private fun markAttached(value: Boolean) {
        if (_state.value.attached != value) _state.update { it.copy(attached = value) }
    }
    private var followJob: Job? = null
    private var eventsJob: Job? = null
    private var workspaceJob: Job? = null
    private var controlJob: Job? = null
    /** The open session's `job/list` stream; the roster it carries is the UI's. */
    private var jobsJob: Job? = null
    /** Bound by the `$events` ready frame; every answer must name it. */
    private var eventClientId: String? = null
    /** The outbox worker, if it is running. */
    private var outboxJob: Job? = null
    /** When the session list was last re-read because a delta named a stranger. */
    private var lastListRereadAt = 0L
    /** Waterfall ids the Host handed back since the last `ready`. */
    private val replayedWaterfalls = mutableSetOf<String>()
    /**
     * Statuses that arrived while a `session/list` read was in flight.
     *
     * A read answers with the Host's state as of the moment it was served, and it
     * lands later than that -- so a turn that ended in between is simply absent
     * from it, and adopting the read wholesale would put the composer back on
     * Stop. These are replayed over the response instead. Session id, newest
     * last; cleared when the read lands. The reference client keeps the same
     * record (`listMutations`) for the same reason.
     */
    private val statusesDuringRead = mutableMapOf<String, MutableList<Boolean>>()
    /**
     * How many `session/list` reads are outstanding.
     *
     * Read and written only under [statusesDuringRead]'s monitor, which is what
     * makes "is a read out?" and "record this against it" one decision rather than
     * two that can interleave.
     */
    private var listReadsInFlight = 0

    fun connect(endpoint: DshEndpoint) {
        // A client from here on, so a socket that is not up yet reads as "being
        // retried" rather than as "connected to nothing".
        markAttached(true)
        disconnect(quiet = true)
        val created = DshClient(endpoint, scope)
        client = created
        // Connecting somewhere else invalidates the previous Host's grouping and
        // archive set, and the drawer waits for the new baseline before drawing a
        // list -- otherwise the old Host's archive choices would hide rows on the
        // new one for a second.
        _state.update {
            it.copy(
                endpoint = endpoint,
                workspaces = emptyList(),
                archived = emptySet(),
                sessions = emptyList(),
                archivedKnown = false,
            )
        }
        created.start()

        // Every logical stream is opened from here, and only from here, so a new
        // socket generation always re-opens all three -- including the first.
        // The follow stream was already handled this way; the other two were
        // opened once and left to their own retries, which is why a socket that
        // came back could leave the queue dock and the question cards dead while
        // the transcript kept working.
        scope.launch(Dispatchers.IO) {
            created.connected.collect { alive ->
                _state.update { it.copy(connected = alive) }
                // Every socket generation re-reads every mirror. This is the only
                // place that does it: see `resync`.
                if (alive) resync()
            }
        }
        scope.launch(Dispatchers.IO) {
            created.log.collect { line -> record(line) }
        }
    }

    /**
     * The policy every long-lived Host stream gets, in one place.
     *
     * These streams are the app's mirrors of the Host's state, and each one arrived
     * with its own copy of this policy -- or, twice, without it. `$events` and the
     * conversation were fixed first; the control stream and then the workspace
     * stream were each found dead in the field later, and the workspace one had been
     * dying *silently*, because `retryWhen` does not see a clean end at all. There is
     * now one function to use, so "did this stream get the policy?" is answered by
     * reading one line instead of auditing four collectors.
     */
    private fun <T> Flow<T>.asHostStream(name: String): Flow<T> =
        resubscribe(delayMillis = 2_000) { cause ->
            record("$name ended: ${cause?.message ?: "stream closed"}; resubscribing")
        }.catch { error ->
            // Re-opening a stream cancels the old one, and a cancellation is this
            // client's own doing: reporting it put a bare coroutine name on screen
            // as an error banner in the middle of a conversation.
            if (error !is kotlinx.coroutines.CancellationException) record("$name stopped: ${error.message}")
        }
    /** Subscribe to forwarded Host events so waterfalls can be answered. */
    private fun openEvents(active: DshClient) {
        eventsJob?.cancel()
        eventsJob = scope.launch(Dispatchers.IO) {
            // A mux that is not up yet, or that just dropped, must not kill the
            // process: `callbackFlow` closing with a cause while nothing collects
            // surfaces as an unhandled exception. Retry until the socket is up --
            // `asHostStream` keeps trying, and the Host replays a pending
            // question to whoever is listening when it is asked.
            try {
            active.events()
                .asHostStream("events")
                .collect { frame: MuxFrame ->
                when (frame) {
                    is MuxFrame.Item -> {
                        when (val host = HostEventCodec.decode(frame.value)) {
                            is HostEvent.Ready -> {
                                eventClientId = host.clientId
                                record("events ready (client ${host.clientId.take(8)})")
                                // The Host replays every unanswered waterfall right
                                // after this frame, so anything held here that does
                                // not come back is settled. Waiting a moment costs
                                // nothing and keeps the replay one batch.
                                replayedWaterfalls.clear()
                                scope.launch(Dispatchers.IO) {
                                    delay(PENDING_AFTER_REPLAY_MS)
                                    _state.update { state ->
                                        state.copy(pending = pendingAfterReplay(state.pending, replayedWaterfalls))
                                    }
                                }
                            }
                            is HostEvent.Waterfall -> {
                                val pending = PendingInteraction.from(host)
                                if (pending == null) {
                                    // Not something this client can present; let
                                    // the Host fall through instead of hanging.
                                    record(
                                        "declining unsupported waterfall ${host.event}; " +
                                            "request=${host.request.toString().take(320)}",
                                    )
                                    eventClientId?.let { id ->
                                        runCatching { active.delegateWaterfall(id, host.eventId) }
                                    }
                                } else {
                                    record("pending ${pending.kind}: ${pending.toolName ?: "?"}")
                                    replayedWaterfalls += host.eventId
                                    _state.update { it.copy(pending = pendingAfter(it.pending, pending)) }
                                }
                            }
                            is HostEvent.Cancelled ->
                                _state.update { it.copy(pending = it.pending.filterNot { p -> p.eventId == host.eventId }) }
                            // Everything else the Host emits is a notification. The
                            // session-state ones keep the drawer live: without them
                            // a session's running dot and its place in the order
                            // only changed on a manual refresh.
                            is HostEvent.Notify -> applySessionDelta(active, host.event, host.args)
                            else -> Unit
                        }
                    }
                    is MuxFrame.Failure -> record("events stream failed: ${frame.code}")
                    else -> Unit
                }
            }
            } catch (error: Throwable) {
                // A transport failure can surface from the socket's own thread;
                // if it escapes here the process dies instead of retrying.
                if (error !is kotlinx.coroutines.CancellationException) record("events stream aborted: ${error.message}")
            }
        }
    }

    /**
     * Apply one pushed session-state change to the list.
     *
     * `api-session/added` carries a whole summary, so it replaces the row outright;
     * `status` and `activity` are one field each and are patched in place, which is
     * what keeps the list live without a `session/list` round trip per event.
     */
    /**
     * Re-read the session list because a delta named a session this client does
     * not know.
     *
     * A delta is a patch: it can update a row, but it cannot create one, because
     * it carries no title, workspace or blank flag. An unknown id therefore means
     * this mirror is missing rows -- the app was disconnected when the session was
     * created, or its list predates it -- and the only repair is to read the list
     * again. Guarded, because one unknown session emits several events.
     */
    private fun rereadList(active: DshClient) {
        val now = System.currentTimeMillis()
        if (now - lastListRereadAt < 2_000) return
        lastListRereadAt = now
        record("session unknown to the list; re-reading it")
        refreshSessions()
    }

    private fun applySessionDelta(active: DshClient, event: String, args: List<JsonElement>) {
        val delta = SessionDelta.from(event, args) ?: return
        val unknown = _state.value.sessions.none { it.sessionId == delta.sessionId }
        if (delta is SessionDelta.Running) {
            // Read state, not the update lambda's copy: the unread rule needs the
            // open conversation and this delta at the same time.
            val current = _state.value
            val unread = unreadAfter(current.unread, delta.sessionId, delta.running, current.conversation?.sessionId)
            if (unread != current.unread) viewStore?.saveUnread(unread)
            // Recorded against any read still outstanding, so a response served
            // before this frame cannot undo it. See `statusesDuringRead`.
            synchronized(statusesDuringRead) {
                if (listReadsInFlight > 0) {
                    statusesDuringRead.getOrPut(delta.sessionId) { mutableListOf() } += delta.running
                }
            }
            _state.update { state -> state.withSessionDelta(delta).copy(unread = unread) }
        } else {
            _state.update { state -> state.withSessionDelta(delta) }
        }
        // A delta patches a row; it cannot create one. An id this list does not
        // have means rows are missing, and only a re-read can supply them.
        if (unknown) rereadList(active)
    }

    /**
     * Follow the Host's workspace browser state.
     *
     * The baseline replaces both grouping and the archive set wholesale, so a
     * reconnect cannot leave a stale membership behind; increments are applied
     * on top. This is what makes an archive chosen on the desktop disappear on
     * the phone, and vice versa.
     */
    private fun openWorkspaces(active: DshClient) {
        workspaceJob?.cancel()
        workspaceJob = scope.launch(Dispatchers.IO) {
            try {
            active.workspaces()
                .asHostStream("workspaces")
                .collect { frame ->
                    val value = (frame as? MuxFrame.Item)?.value ?: return@collect
                    val obj = value as? kotlinx.serialization.json.JsonObject ?: return@collect
                    when (obj["type"]?.let { (it as? JsonPrimitive)?.contentOrNull }) {
                        "baseline" -> runCatching {
                            DshWire.json.decodeFromJsonElement(
                                WorkspaceBaseline.serializer(),
                                obj["value"] ?: obj,
                            )
                        }.getOrNull()?.let { baseline ->
                            record("workspaces: ${baseline.items.size} groups, ${baseline.archivedSessionIds.size} archived")
                            _state.update {
                                it.copy(
                                    workspaces = baseline.items,
                                    archived = baseline.archivedSessionIds.toSet(),
                                    archivedKnown = true,
                                    workspaceFailed = false,
                                )
                            }
                        }
                        "upsert" -> runCatching {
                            DshWire.json.decodeFromJsonElement(
                                WorkspaceIncrement.serializer(),
                                obj["value"] ?: obj,
                            )
                        }.getOrNull()?.workspace?.let { updated ->
                            _state.update { current ->
                                val next = current.workspaces.filterNot { it.workspaceId == updated.workspaceId } + updated
                                current.copy(workspaces = next.sortedBy { it.createdAt ?: "" })
                            }
                        }
                        // The Host pushes the whole archive set whenever it changes,
                        // including for a change made on another client. Without this
                        // branch the drawer kept showing a session archived on the
                        // desktop, and vice versa, until a manual refresh.
                        "archived" -> {
                            val ids = (obj["archivedSessionIds"] as? JsonArray)
                                ?.mapNotNull { it.jsonPrimitive.contentOrNull }
                            if (ids != null) {
                                record("archived set: ${ids.size}")
                                _state.update {
                                    it.copy(archived = ids.toSet(), archivedKnown = true)
                                }
                            }
                        }
                        "removed" -> {
                            val workspaceId = obj["workspaceId"]?.jsonPrimitive?.contentOrNull
                            if (workspaceId != null) {
                                _state.update { current ->
                                    current.copy(
                                        workspaces = current.workspaces.filterNot { it.workspaceId == workspaceId },
                                    )
                                }
                            }
                        }
                    }
                }
            } catch (error: Throwable) {
                if (error !is kotlinx.coroutines.CancellationException) record("workspaces stream aborted: ${error.message}")
            }
        }
    }

    /** Archive one session on the Host; every client sees the resulting set. */
    fun archive(sessionId: String) {
        val active = client ?: return
        scope.launch(Dispatchers.IO) {
            runCatching { active.archiveSession(sessionId) }
                .onSuccess { ids ->
                    record("archived (${ids.size} total)")
                    _state.update { it.copy(archived = ids.toSet()) }
                }
                .onFailure { record("archive failed: ${it.message}") }
        }
    }

    /** Load the model catalog once, for the picker. */
    fun loadCatalog() {
        val active = client ?: return
        if (_state.value.catalog != null) return
        scope.launch(Dispatchers.IO) {
            runCatching { active.modelCatalog() }
                .onSuccess { catalog ->
                    record("catalog: ${catalog.groups.size} providers")
                    _state.update { it.copy(catalog = catalog) }
                }
                .onFailure { record("catalog failed: ${it.message}") }
        }
    }

    /** Switch model and reasoning effort for the open conversation. */
    fun selectModel(provider: String, model: String, reasoningEffort: String?) {
        val active = client ?: return
        val conversation = _state.value.conversation ?: return
        scope.launch(Dispatchers.IO) {
            runCatching { active.selectModel(conversation.sessionId, provider, model, reasoningEffort) }
                .onSuccess { selected ->
                    record("model: ${selected.provider}/${selected.model} ${selected.reasoningEffort ?: ""}")
                    _state.update { it.copy(selection = selected) }
                }
                .onFailure { record("selectModel failed: ${it.message}") }
        }
    }

    /** Run a slash command such as `/compact` against the open conversation. */
    /**
     * Submit one composer line: a slash command if the Host knows one, a message
     * otherwise.
     *
     * The Host is the one that decides, not this client's copy of the command
     * list -- an unrecognised line comes back as an answer with no value rather
     * than an error, and then it *is* a message, which is what the web client does
     * with it too. A line this client never sends anywhere is worse than either.
     *
     * What the command did is not reported here: the Host logs `command/run` and
     * `command/done` into the session, and those are rows like any other. The RPC
     * only says whether the line was a command at all.
     */
    fun runCommand(line: String) {
        val active = client ?: return
        val conversation = _state.value.conversation ?: return
        scope.launch(Dispatchers.IO) {
            runCatching { active.runCommand(conversation.sessionId, line) }
                .onSuccess { matched ->
                    if (matched) {
                        record("command: $line")
                    } else {
                        record("not a command, sending it as a message: $line")
                        send(line)
                    }
                }
                .onFailure { error ->
                    // Silence here is what made the reader think a command had
                    // worked: the row they were looking for never came and nothing
                    // said why.
                    record("command failed: ${error.message}")
                    noteRow("command not sent: ${error.message}")
                }
        }
    }

    /** Put one line of this client's own into the transcript, where the reader is looking. */
    private fun noteRow(text: String) {
        val key = "note:${UUID.randomUUID()}"
        _state.update { current ->
            val live = current.conversation ?: return@update current
            current.copy(conversation = live.copy(items = live.items + TranscriptItem.Note(key, text)))
        }
    }

    /**
     * Answer a user-questions request.
     *
     * The waterfall's return value is the structured batch
     * `{answers:[{id, selected, custom?}]}`, keyed by the caller's question ids,
     * so one call answers the whole batch -- the reader works through the
     * questions one at a time, but the Host is given all of the answers at once.
     * The value is assembled by [QuestionFlow], which is where the rules live.
     */
    fun answerQuestions(interaction: PendingInteraction, value: JsonObject) {
        val active = client ?: return
        val clientId = eventClientId ?: return
        scope.launch(Dispatchers.IO) {
            runCatching { active.answerWaterfall(clientId, interaction.eventId, value) }
                .onSuccess { record("answered ${interaction.questions.size} question(s)") }
                .onFailure { record("answer failed: ${it.message}") }
            _state.update { it.copy(pending = it.pending.filterNot { p -> p.eventId == interaction.eventId }) }
        }
    }

    /** Answer one pending interaction; the value is the waterfall's return value. */
    fun answer(interaction: PendingInteraction, value: String) {
        val active = client ?: return
        val clientId = eventClientId ?: return
        scope.launch(Dispatchers.IO) {
            runCatching { active.answerWaterfall(clientId, interaction.eventId, JsonPrimitive(value)) }
                .onSuccess { record("answered ${interaction.kind}: $value") }
                .onFailure { record("answer failed: ${it.message}") }
            _state.update { it.copy(pending = it.pending.filterNot { p -> p.eventId == interaction.eventId }) }
        }
    }

    fun disconnect(quiet: Boolean = false) {
        followJob?.cancel()
        followJob = null
        eventsJob?.cancel()
        eventsJob = null
        workspaceJob?.cancel()
        workspaceJob = null
        controlJob?.cancel()
        controlJob = null
        jobsJob?.cancel()
        jobsJob = null
        eventClientId = null
        _state.update { it.copy(pending = emptyList()) }
        client?.stop()
        client = null
        markAttached(false)
        _state.update {
            it.copy(connected = false, conversation = if (quiet) it.conversation else null)
        }
    }

    /**
     * Drop the transport, the way a phone in a lift does.
     *
     * Exposed for the live harness: "after a reconnect, is every mirror re-read?"
     * is not observable from outside any other way, and it is exactly where the
     * session list and the archive set went stale.
     */
    internal fun dropTransport(): Boolean = client?.dropSocket() == true

    /**
     * Re-read the two mirrors that have no per-frame heartbeat.
     *
     * The session list and the workspace/archive set change rarely and are read,
     * not streamed: everything else about them arrives as a delta on a stream
     * that resubscribes itself. Cheap enough to run on every foreground, which is
     * what makes a phone that has been asleep for an hour show the truth the
     * moment it is picked up.
     */
    fun refreshLists() {
        val active = client ?: return
        // Deliberately not coalesced, though a flapping link re-reads a few
        // hundred kilobytes each time: the re-read is what makes a reconnect
        // correct, and the control baseline -- which has to be fetched anyway
        // when that stream is re-opened -- dominates the cost. A rate limit here
        // only bought a mirror that stayed stale for as long as it lasted, which
        // is the bug this whole path exists to prevent.
        refreshSessions()
        openWorkspaces(active)
    }

    /**
     * Bring every mirror of the Host's state back in step.
     *
     * The app mirrors five things: the session list, the workspace and archive
     * set, the control stream (queues, usage, jobs), the forwarded-event stream
     * (session status, waterfalls), and the open conversation. Each arrived with
     * its own reconnection, and each was added to some of the places that
     * re-establish them -- so a socket that came back rebuilt three of the five,
     * a workspace stream that ended cleanly rebuilt none, and a process that had
     * been frozen rebuilt nothing until it was killed. Session state and the
     * archive set went stale this way more than once, in exactly that pattern.
     *
     * One function, called from the transport observer, from the foreground, and
     * from the drawer's Refresh, is the fix: there is no list of mirrors to keep
     * up to date, because there is one list.
     */
    fun resync() {
        val active = client ?: return
        record("resync")
        // Before anything else: whatever the reader typed while the link was down
        // goes out now, in the order it was typed.
        kickOutbox(active)
        refreshLists()
        openControl(active)
        openEvents(active)
        _state.value.conversation?.let { conversation ->
            openFollow(conversation.sessionId, conversation.title)
            openJobs(active, conversation.sessionId)
        }
    }

    /**
     * Follow the Host's live control state: the projections a session is drawn
     * from -- its pending input, its usage, how full the window is.
     *
     * Separate from the events stream because it is a different kind of fact. The
     * events stream says what happened (a waterfall to answer, a session's running
     * flag); this says what a session's state *is*, and its frames are complete
     * values rather than deltas, so a dropped frame is repaired by the next one.
     */
    private fun openControl(active: DshClient) {
        controlJob?.cancel()
        controlJob = scope.launch(Dispatchers.IO) {
            active.control()
                .asHostStream("control")
                .collect { frame: MuxFrame ->
                    if (frame !is MuxFrame.Item) return@collect
                    applyControl(frame.value)
                }
        }
    }

    /** Fold one `session/control` frame, logging what a baseline turned out to hold. */
    private fun applyControl(value: JsonElement) {
        _state.update { it.withControlFrame(value) }
        val obj = value as? JsonObject ?: return
        if (obj["type"]?.jsonPrimitive?.contentOrNull != "baseline") return
        val sessions = ((obj["value"] as? JsonObject)?.get("projections") as? JsonObject)?.size ?: 0
        // Read back from the state rather than counted again here: the line is
        // about what this client now believes, which is the thing worth seeing in
        // the log when a dock looks wrong.
        record("control baseline: $sessions sessions with projections, ${_state.value.queues.size} with pending input")
    }

    /**
     * Follow one session's background-job roster.
     *
     * Its own stream: `job/list` answers with the whole set a session can see, on
     * open and on every change, so a reconnect needs no separate read. Opened for
     * the conversation that is on screen, because that is the only roster the UI
     * draws -- the drawer's rows and the transcript do not show other sessions'
     * jobs.
     */
    private fun openJobs(active: DshClient, sessionId: String) {
        jobsJob?.cancel()
        jobsJob = scope.launch(Dispatchers.IO) {
            active.jobs(sessionId)
                .asHostStream("jobs")
                .collect { frame: MuxFrame ->
                    if (frame !is MuxFrame.Item) return@collect
                    _state.update { it.withJobRows(sessionId, frame.value) }
                }
        }
    }

    /** Load the commands the Host offers this session, for the `/` menu. */
    private fun loadCommands(sessionId: String) {
        val active = client ?: return
        scope.launch(Dispatchers.IO) {
            runCatching { active.listCommands(sessionId) }
                .onSuccess { list ->
                    record("commands: ${list.size}")
                    _state.update { it.copy(commands = list) }
                }
                .onFailure { record("commands/list failed: ${it.message}") }
        }
    }

    /**
     * Queue a message for the next turn: what the composer does while busy.
     *
     * The blank check lives in [send], which knows that a staged file is a message
     * even when the box is empty.
     */
    fun enqueue(text: String) {
        send(text, mode = "queue")
    }

    /**
     * Take one staged file for the open conversation: upload it, and keep its chip
     * on screen while that happens.
     *
     * [file] must be a copy this app owns -- [PickedFiles.stage] is what makes one
     * -- and ownership passes here: the draft, and the outbox entry it becomes,
     * delete it once the Host has the bytes. The upload runs on its own coroutine
     * so the composer stays usable, and the chip reports progress, a refusal, or
     * the network failing without the reader having to guess which happened.
     *
     * A file past [Attachments.MAX_BYTES] never leaves the phone: the Host would
     * take it (it streams to disk with no cap of its own), but a phone that
     * silently spends a hundred megabytes of Wi-Fi on a mis-tap is not being
     * polite.
     */
    fun attach(file: java.io.File, name: String?, mediaType: String?, bytes: Long = -1) {
        val conversation = _state.value.conversation ?: run {
            PickedFiles.drop(file.absolutePath)
            return
        }
        val safe = Attachments.safeName(name)
        val size = if (bytes >= 0) bytes else file.length()
        // Both of these are refusals with nothing left to retry, so they are a line
        // under the composer rather than a chip whose Retry can only fail again.
        if (size > Attachments.MAX_BYTES) {
            PickedFiles.drop(file.absolutePath)
            _state.update {
                it.copy(
                    attachmentError = "$safe is ${Attachments.sizeText(size)} — past this app's " +
                        "${Attachments.sizeText(Attachments.MAX_BYTES)} limit",
                )
            }
            return
        }
        if (size <= 0) {
            PickedFiles.drop(file.absolutePath)
            _state.update { it.copy(attachmentError = "$safe is empty, so there is nothing to send") }
            return
        }
        val draft = DraftAttachment(
            id = UUID.randomUUID().toString(),
            sessionId = conversation.sessionId,
            name = safe,
            bytes = size,
            mediaType = mediaType,
            path = file.absolutePath,
        )
        _state.update { it.copy(attachments = it.attachments + draft, attachmentError = null) }
        upload(draft)
    }

    /** Drop one draft, and the copy it was staged from. */
    fun removeAttachment(id: String) {
        val draft = _state.value.attachments.firstOrNull { it.id == id }
        if (draft != null) PickedFiles.drop(draft.path)
        _state.update { current -> current.copy(attachments = current.attachments.filterNot { it.id == id }) }
    }

    /** Try one failed upload again; the copy is still on disk, so nothing is re-picked. */
    fun retryAttachment(id: String) {
        val draft = _state.value.attachments.firstOrNull { it.id == id } ?: return
        if (draft.state != AttachmentState.Failed) return
        val retrying = draft.copy(state = AttachmentState.Uploading, sent = 0, error = null)
        _state.update { current ->
            current.copy(attachments = current.attachments.map { if (it.id == id) retrying else it }, attachmentError = null)
        }
        upload(retrying)
    }

    /** Note something about the last pick or send that had no chip of its own. */
    fun attachmentProblem(reason: String) {
        _state.update { it.copy(attachmentError = reason) }
    }

    /** Clear the composer's own error line, e.g. when the reader starts typing again. */
    fun clearAttachmentProblem() {
        if (_state.value.attachmentError != null) _state.update { it.copy(attachmentError = null) }
    }

    private fun upload(draft: DraftAttachment) {
        val active = client ?: run {
            failAttachment(draft.id, "not connected")
            return
        }
        scope.launch(Dispatchers.IO) {
            val result = runCatching {
                active.uploadFile(draft.sessionId, draft.name, java.io.File(draft.path)) { sent ->
                    // The client reports every 256 KiB, so this is a handful of
                    // updates over a long upload rather than one per socket write.
                    _state.update { current ->
                        current.copy(attachments = current.attachments.map { if (it.id == draft.id) it.copy(sent = sent) else it })
                    }
                }
            }
            result.onSuccess { uploaded ->
                record("upload: ${draft.name} ${Attachments.sizeText(draft.bytes)} → ${uploaded.receiptId?.take(8)}")
                _state.update { current ->
                    current.copy(
                        attachments = current.attachments.map {
                            if (it.id != draft.id) it
                            else it.copy(state = AttachmentState.Ready, sent = it.bytes, receiptId = uploaded.receiptId)
                        },
                    )
                }
            }.onFailure { error ->
                record("upload failed: ${draft.name}: ${error.message}")
                failAttachment(draft.id, error.message ?: error::class.simpleName ?: "upload failed")
            }
        }
    }

    /**
     * Mark one draft as failed, and say why.
     *
     * The staged copy is kept: the failures that reach here are the network's, and
     * a retry then costs one tap instead of a second trip through the picker.
     */
    private fun failAttachment(id: String, reason: String) {
        _state.update { current ->
            current.copy(
                attachments = current.attachments.map {
                    if (it.id != id) it else it.copy(state = AttachmentState.Failed, error = reason)
                },
            )
        }
    }

    /**
     * Send one message, showing it before the Host has it.
     *
     * The row this adds is retired by the durable message it becomes (matched on
     * the prompt identity the Host echoes back), so the swap is a replacement
     * rather than a second copy -- and if the send never lands, the row is still
     * there saying so. Sending used to leave nothing on screen until a turn read
     * it, which on a long tool call is minutes and, if the Host dropped it, is
     * never.
     */
    fun send(text: String, mode: String = "steer") {
        val active = client ?: return
        val conversation = _state.value.conversation ?: return
        val drafts = _state.value.attachments.filter { it.sessionId == conversation.sessionId }
        if (text.isBlank() && drafts.isEmpty()) return
        // A half-uploaded file must not become a message without it: the reader
        // would never learn the difference from the transcript.
        Attachments.unsendable(drafts)?.let { reason ->
            _state.update { it.copy(attachmentError = reason) }
            return
        }
        val entry = OutboxEntry(
            rpcId = UUID.randomUUID().toString(),
            sessionId = conversation.sessionId,
            text = text,
            mode = mode,
            attachments = drafts.map { it.toOutbox() },
        )
        // By id, not by value: an upload that finished between reading the drafts
        // and this update has already changed one of them, and a set subtraction
        // would then leave that chip in the composer while the message it went
        // into is already on screen.
        val sent = drafts.map { it.id }.toSet()
        _state.update { current ->
            val live = current.conversation ?: return@update current
            current.copy(
                conversation = live.copy(items = live.items + pendingRow(entry)),
                outbox = current.outbox + entry,
                // Ownership moves to the entry, which is what deletes the copies
                // once the Host has them.
                attachments = current.attachments.filterNot { it.id in sent },
                attachmentError = null,
            )
        }
        saveOutbox()
        kickOutbox(active)
    }

    /** The transcript row one outbox entry is shown as. */
    private fun pendingRow(entry: OutboxEntry) = TranscriptItem.Pending(
        key = TranscriptItem.Pending.keyOf(entry.rpcId),
        rpcId = entry.rpcId,
        text = entry.text,
        note = Outbox.note(entry),
        attachments = entry.attachments.map { it.row() },
    )

    /**
     * Try to deliver what the outbox holds, oldest first, until it is empty.
     *
     * One worker, kicked by a send and by every reconnect, so a message typed on
     * a dead link goes out by itself the moment the link is back -- no retyping,
     * no button. A failure the network caused is retried with a backoff; a
     * refusal from the Host ends the entry and says so on its row.
     */
    private fun kickOutbox(active: DshClient) {
        if (outboxJob?.isActive == true) return
        outboxJob = scope.launch(Dispatchers.IO) {
            while (true) {
                val entry = _state.value.outbox.firstOrNull() ?: return@launch
                // A request that is merely slow looks exactly like one that has
                // been forgotten, so it says which it is while it is in flight --
                // and the stream ages go to the log, because "connected but
                // silent" is the state a weak link hides in.
                val slow = scope.launch(Dispatchers.IO) {
                    delay(SLOW_REQUEST_MS)
                    record("slow request; streams: ${active.streamAges()}")
                    markRow(entry.rpcId, note = "network is slow — still sending…")
                }
                val failure = runCatching {
                    active.promptContent(entry.sessionId, contentOf(entry), entry.mode, entry.rpcId)
                }.exceptionOrNull()
                slow.cancel()
                if (failure == null) {
                    record("outbox: delivered ${entry.rpcId.take(8)}")
                    // The row stays: it is retired by the message the Host logs,
                    // which is the only proof it was read. The copies go now --
                    // the Host has the bytes, and everything after this reads the
                    // message back from the log.
                    _state.update { current -> current.copy(outbox = current.outbox.filterNot { it.rpcId == entry.rpcId }) }
                    saveOutbox()
                    dropCopies(entry)
                    continue
                }
                if (!Outbox.worthRetrying(failure)) {
                    record("outbox: refused ${entry.rpcId.take(8)}: ${failure.message}")
                    _state.update { current -> current.copy(outbox = current.outbox.filterNot { it.rpcId == entry.rpcId }) }
                    saveOutbox()
                    dropCopies(entry)
                    markRow(entry.rpcId, failure = "not sent: ${failure.message}")
                    continue
                }
                val attempts = entry.attempts + 1
                record("outbox: attempt $attempts failed (${failure.message}); retrying")
                val retrying = entry.copy(attempts = attempts, lastError = failure.message)
                _state.update { current ->
                    current.copy(outbox = current.outbox.map { if (it.rpcId == entry.rpcId) retrying else it })
                }
                saveOutbox()
                markRow(entry.rpcId, note = Outbox.note(retrying))
                delay(Outbox.delayMillis(attempts))
            }
        }
    }

    /**
     * The prompt content one outbox entry stands for.
     *
     * Rebuilt on every attempt from the entry alone, which is what lets a message
     * sit in the outbox across a restart: a file is cited by the receipt its
     * upload already returned, and an image is re-read from this app's copy and
     * encoded again. An image whose copy has gone is sent as its receipt instead
     * -- the file reaches the Host either way -- rather than dropped from a
     * message the reader believes carries it.
     */
    private suspend fun contentOf(entry: OutboxEntry): List<PromptContent> = withContext(Dispatchers.IO) {
        val files = entry.attachments.map { attachment ->
            PromptFile(
                kind = if (attachment.isImage) AttachmentKind.Image else AttachmentKind.File,
                name = attachment.name,
                mediaType = attachment.mediaType,
                receiptId = attachment.receiptId,
                data = if (attachment.isImage) base64Of(attachment.path) else null,
            )
        }
        Attachments.content(entry.text, files)
    }

    /** One copy's bytes as canonical base64, or null when the copy cannot be read. */
    private fun base64Of(path: String?): String? = runCatching {
        val file = java.io.File(path ?: return null)
        if (!file.isFile) return null
        java.util.Base64.getEncoder().encodeToString(file.readBytes())
    }.getOrNull()

    /** Delete the staged copies one entry owns; the Host has them, or refused them. */
    private fun dropCopies(entry: OutboxEntry) {
        entry.attachments.forEach { PickedFiles.drop(it.path) }
    }

    /** Update one row's state, wherever it is (the open conversation, usually). */
    private fun markRow(rpcId: String, note: String? = null, failure: String? = null) {
        val key = TranscriptItem.Pending.keyOf(rpcId)
        _state.update { current ->
            val live = current.conversation ?: return@update current
            if (live.items.none { it.key == key }) return@update current
            current.copy(
                conversation = live.copy(
                    items = live.items.map { row ->
                        if (row.key != key) row else (row as TranscriptItem.Pending).copy(note = note, failure = failure)
                    },
                ),
            )
        }
    }

    private fun saveOutbox() {
        viewStore?.saveOutbox(OutboxCodec.encode(_state.value.outbox))
    }

    /** Mutate one pending queue row; the Host's snapshot is what redraws it. */
    fun queueAction(item: QueuedItem, action: JsonObject, what: String) {
        val active = client ?: return
        val sessionId = _state.value.conversation?.sessionId ?: return
        scope.launch(Dispatchers.IO) {
            runCatching { active.updateQueue(sessionId, item.id, action) }
                .onSuccess {
                    record("queue $what: ${item.id.take(8)}")
                    _state.update { current ->
                        val live = current.conversation ?: return@update current
                        current.copy(
                            queueError = null,
                            editingQueued = null,
                            // Removing a message is the reader withdrawing it, so
                            // its row goes too: an echo left behind would claim a
                            // message the reader has just deleted is still coming.
                            conversation = if (action["kind"]?.jsonPrimitive?.contentOrNull == "remove") {
                                live.copy(items = live.items.filterNot { row ->
                                    row is TranscriptItem.Pending && row.rpcId == item.rpcId
                                })
                            } else {
                                live
                            },
                        )
                    }
                }
                .onFailure { error ->
                    // A dropped response and a refusal look the same from here --
                    // the action may well have taken effect -- and the reader can
                    // do nothing with "it may have already started sending". So
                    // the queue is re-read from the Host, and what the reader is
                    // told is what that read says.
                    record("queue $what unresolved: ${error.message}")
                    unresolved("$what")
                }
        }
    }

    /**
     * Say that a request did not come back cleanly, and re-read the Host.
     *
     * The alternative -- an error that guessed what happened -- told the reader
     * their message "may have already started sending" when the truth is that
     * this client no longer knows the queue. Asking again is the only answer that
     * is not a guess, and it is what the next frame would have done anyway.
     */
    private fun unresolved(what: String) {
        _state.update { it.copy(queueError = "$what: the network dropped that request — re-read from the Host") }
        resync()
    }

    /** Begin editing a queued message in the composer. */
    fun editQueued(item: QueuedItem) {
        if (!item.editable) {
            _state.update { it.copy(queueError = "Only text messages can be edited.") }
            return
        }
        _state.update { it.copy(editingQueued = item, queueError = null) }
    }

    /** Abandon an in-progress queue edit. */
    fun cancelQueueEdit() {
        _state.update { it.copy(editingQueued = null, queueError = null) }
    }

    fun refreshSessions() {
        val active = client ?: run {
            record("refresh skipped: no client yet")
            return
        }
        scope.launch(Dispatchers.IO) {
            _state.update { it.copy(sessionsError = null) }
            // The harness may not be reachable yet on the first attempt (the app
            // starts before the network settles), so retry rather than leaving an
            // empty list that looks like "no sessions".
            var attempt = 0
            while (true) {
                // Counted around the request, not around the whole retry loop:
                // what has to be explained is a status that arrives while *this*
                // request is out, because that is the window in which the response
                // can be older than the flag it would overwrite.
                synchronized(statusesDuringRead) { listReadsInFlight++ }
                val result = runCatching { active.listSessionsDetailed() }
                val since = synchronized(statusesDuringRead) {
                    listReadsInFlight--
                    val held = statusesDuringRead.toMap()
                    // Only a landing read clears them, so a slow one cannot be
                    // starved by the next attempt's bookkeeping.
                    if (listReadsInFlight == 0) statusesDuringRead.clear()
                    held
                }
                result.onSuccess { (sessions, bytes) ->
                    record("session/list ok: ${sessions.size} sessions, ${bytes}B")
                    // Seed usage from the summaries: the control stream is the
                    // live source, but a reader who opens the drawer before its
                    // baseline lands should not see an empty meter.
                    val seeded = sessions.mapNotNull { summary ->
                        Metrics.from(projectionsOf(summary.projections))
                            .takeUnless { it.isEmpty }
                            ?.let { summary.sessionId to it }
                    }.toMap()
                    _state.update {
                        it.copy(
                            sessions = sessions,
                            sessionsBytes = bytes,
                            sessionsError = null,
                            metrics = seeded + it.metrics,
                            // The one read that repairs a `running` flag this
                            // client missed: the Host does not replay a status
                            // emit, so a turn that ended while the socket was down
                            // is only ever visible here. Without this the drawer's
                            // dot went out and the composer's Stop button did not
                            // -- the same flag, read from two places.
                            conversation = it.conversation?.let { open ->
                                open.copy(
                                    running = runningFromList(
                                        sessionId = open.sessionId,
                                        sessions = sessions,
                                        fallback = open.running,
                                        since = since[open.sessionId].orEmpty(),
                                    ),
                                )
                            },
                        )
                    }
                    return@launch
                }.onFailure { error ->
                    val message = "${error::class.simpleName}: ${error.message}"
                    record("session/list failed (attempt ${attempt + 1}): $message")
                    _state.update { it.copy(sessionsError = message) }
                }
                if (++attempt >= 10) return@launch
                delay(2_000)
            }
        }
    }

    /**
     * Append one line to the in-app log and to logcat.
     *
     * The drawer renders the log at the end of the session list, which is
     * unreachable once a harness has dozens of sessions; logcat is what makes
     * these events observable while the UI is still being built.
     */
    private fun record(line: String) {
        Log.i(TAG, line)
        _state.update { it.copy(log = (listOf(line) + it.log).take(80)) }
    }

    /** Mark a session as looked at, which is what clears its unread state. */
    fun markRead(sessionId: String) {
        _state.update { current ->
            if (sessionId !in current.unread) {
                current
            } else {
                val next = current.unread - sessionId
                viewStore?.saveUnread(next)
                current.copy(unread = next)
            }
        }
    }

    fun openSession(session: SessionSummary) {
        markRead(session.sessionId)
        // The summary already carries the session's model selection inside its
        // projections, so the picker opens showing the truth rather than waiting
        // for a catalog round trip.
        val selection = projectionsOf(session.projections)
            ?.modelSelection
            ?.let { it.next ?: it.lastUsed }
        _state.update {
            it.copy(
                conversation = Conversation(
                    sessionId = session.sessionId,
                    title = session.title,
                    running = session.running,
                    workspaceRoot = session.cwd,
                ),
                // Turn numbers and message ids restart per session, so the
                // fold's memory is not carried across.
                fold = null,
                selection = selection,
                // Figures are keyed by path and belong to the transcript that
                // referenced them: another session's are not drawn, so holding
                // them would be memory spent on nothing.
                figures = emptyMap(),
            )
        }
        openFollow(session.sessionId, session.title)
        client?.let { openJobs(it, session.sessionId) }
        loadCatalog()
        loadCommands(session.sessionId)
    }

    /**
     * Open one file reference in the preview sheet.
     *
     * The argument is what the reply wrote -- `out/report.md#L24`, `<fig (1).png>`,
     * an absolute path -- because that is what the transcript holds. The harness
     * tells the model to
     * deliver a file by linking it, with the destination relative to the working
     * directory or absolute, so both spellings arrive here and the resolution is
     * the Host's own rule ([resolveWorkspacePath]).
     *
     * The read itself is host-side over `workspaceFiles/read`, the only path that
     * can see a file the harness wrote outside the app sandbox.
     *
     * [base] is the folder a relative destination is resolved against, for a
     * caller that is not the transcript -- a document's own links are relative to
     * the document. Null means the session's working directory, which is what a
     * message's references are relative to.
     */
    fun previewFile(reference: String, base: String? = null) {
        val ref = (linkTargetOf(reference) as? LinkTarget.File)?.ref
        if (ref == null) {
            // A destination that names no file -- a fragment, a foreign scheme --
            // is not a read that failed, but a tap that had nothing behind it.
            _state.update {
                it.copy(
                    preview = FilePreview.Failed(
                        unwrapDestination(reference),
                        "This link does not name a file on the host, so there is nothing to open.",
                    ),
                )
            }
            return
        }
        openPreview(ref, base)
    }

    /**
     * Open a path the Host itself named -- a file a `present` call declared.
     *
     * A declared path is not a link destination and must not be read as one: a
     * link destination carries syntax (`<...>`, `#L24`, `?query`) that has to be
     * taken apart, while a path is already a path, and one that happens to be
     * spelled like a scheme (`notes:24.md` is a legal file name) or to hold a `#`
     * would be mangled by that reading. The distinction is the web client's: it
     * classifies Markdown destinations, and hands a presented path straight to
     * the file address.
     */
    fun previewPath(path: String) = openPreview(FileRef(path), base = null)

    /**
     * Show one image the reader attached, in the same sheet a figure opens in.
     *
     * The bytes come back from `session/attachment`, which is the only read an
     * attachment has: the Host hands back a normalized image by the id its durable
     * block carries, and nothing else -- a file attachment is stored byte for
     * byte but has no client-facing read, which is why a file's chip stays a chip.
     */
    fun previewAttachment(sessionId: String, attachment: MessageAttachment) {
        val id = attachment.attachmentId
        val name = attachment.name
        val active = client
        if (id == null || active == null) {
            _state.update { it.copy(preview = FilePreview.Failed(name, "this attachment cannot be read back")) }
            return
        }
        _state.update { it.copy(previewLoading = name) }
        scope.launch(Dispatchers.IO) {
            val preview = runCatching { active.readAttachment(sessionId, id) }.fold(
                onSuccess = { bytes ->
                    FilePreview.Bitmap(
                        path = name,
                        bytes = bytes,
                        mime = imageMimeOf(bytes),
                        totalBytes = attachment.bytes,
                    )
                },
                onFailure = { error -> FilePreview.Failed(name, error.message ?: "the read failed") },
            )
            _state.update { it.copy(preview = preview, previewLoading = null) }
        }
    }

    private fun openPreview(ref: FileRef, base: String?) {
        val session = _state.value.conversation
        val resolved = resolveWorkspacePath(base ?: session?.workspaceRoot, ref.path)
        val active = client
        if (active == null || session == null) {
            _state.update { it.copy(preview = FilePreview.Failed(resolved, "Not connected.", ref.lines)) }
            return
        }
        _state.update { it.copy(previewLoading = resolved) }
        scope.launch(Dispatchers.IO) {
            val preview = readPreview(active, session.sessionId, resolved, ref.lines)
            _state.update { it.copy(preview = preview, previewLoading = null) }
        }
    }

    /**
     * Load a figure a reply drew, so the transcript can show it where it was
     * written.
     *
     * [path] is already resolved (the transcript knows the base the reference was
     * written against). The bytes are read once per path and kept, because a
     * transcript redraws constantly and a figure is the largest thing in it; the
     * cache is bounded by [MAX_FIGURES] so an ordinary session cannot grow it
     * without limit.
     */
    fun loadFigure(path: String) {
        val active = client ?: return
        val session = _state.value.conversation ?: return
        if (_state.value.figures.containsKey(path)) return
        _state.update { it.copy(figures = boundedFigures(it.figures + (path to FigureState.Loading))) }
        scope.launch(Dispatchers.IO) {
            val state = runCatching { active.readWorkspaceBytes(session.sessionId, path) }.fold(
                onSuccess = { bytes -> FigureState.Ready(bytes, imageMimeOf(bytes)) },
                onFailure = { error -> FigureState.Failed(explainReadFailure(error.message.orEmpty())) },
            )
            _state.update { it.copy(figures = boundedFigures(it.figures + (path to state))) }
        }
    }

    /**
     * Keep the figure cache to its newest [MAX_FIGURES] entries.
     *
     * Insertion order, not use order: the transcript draws what it holds in the
     * order it holds it, so the oldest read is the one furthest up the
     * conversation and the least likely to be looked at again. An evicted figure
     * is not lost -- the row falls back to the file's name, and the tap that
     * opens it still reads it through the sheet.
     */
    private fun boundedFigures(figures: Map<String, FigureState>): Map<String, FigureState> {
        if (figures.size <= MAX_FIGURES) return figures
        return figures.entries.drop(figures.size - MAX_FIGURES).associate { it.key to it.value }
    }

    /**
     * Read a deliverable, text first and bytes second.
     *
     * The text endpoint is the cheap path and refuses anything non-UTF-8; when it
     * refuses, the bytes endpoint answers the question the reader actually asked,
     * which for a figure is "show me the picture".
     */
    private suspend fun readPreview(
        active: DshClient,
        sessionId: String,
        path: String,
        lines: IntRange? = null,
    ): FilePreview {
        val asText = runCatching { active.readWorkspaceFile(sessionId, path) }
        asText.getOrNull()?.let {
            return FilePreview.Text(path, it.text, truncated = it.truncated, lines = lines)
        }
        val textFailure = asText.exceptionOrNull()?.message.orEmpty()
        if (!textFailure.contains("not-text")) {
            return FilePreview.Failed(path, explainReadFailure(textFailure), lines)
        }
        val asBytes = runCatching { active.readWorkspaceBytes(sessionId, path) }
        val bytes = asBytes.getOrNull()
            ?: return FilePreview.Failed(path, explainReadFailure(asBytes.exceptionOrNull()?.message.orEmpty()), lines)
        return FilePreview.Bitmap(path, bytes, imageMimeOf(bytes), bytes.size.toLong(), lines)
    }

    /**
     * The image type of a byte array, or null when it is not one this can draw.
     *
     * Magic bytes rather than the extension: a deliverable named `.png` that is
     * really a PDF would otherwise be handed to the bitmap decoder, fail, and
     * report a decode error instead of the truth.
     */
    private fun imageMimeOf(bytes: ByteArray): String? = when {
        bytes.size >= 8 && bytes[0] == 0x89.toByte() && bytes[1] == 'P'.code.toByte() &&
            bytes[2] == 'N'.code.toByte() && bytes[3] == 'G'.code.toByte() -> "image/png"
        bytes.size >= 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() &&
            bytes[2] == 0xFF.toByte() -> "image/jpeg"
        bytes.size >= 6 && bytes[0] == 'G'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() -> "image/gif"
        bytes.size >= 12 && bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() &&
            bytes[10] == 'B'.code.toByte() && bytes[11] == 'P'.code.toByte() -> "image/webp"
        else -> null
    }

    /**
     * Turn a Host read refusal into something a reader can act on.
     *
     * The wire error is precise but written for a developer: `workspace-file/
     * not-text` says nothing about what to do, and this sheet is often the first
     * thing that tells someone the deliverable is a figure rather than a
     * document.
     */
    private fun explainReadFailure(message: String): String = when {
        message.contains("not-text") ->
            "This file is neither text nor an image this build can draw, so there is nothing to show here."
        // A reply links a folder as readily as a file -- `[figures](<out/figures/>)`
        // is how a turn points at where the figures went -- and a folder is not a
        // missing file: the difference is the whole answer the reader needs.
        message.contains("not-regular-file") ->
            "This path is a folder, not a file. Open a file inside it from the host at the path above."
        message.contains("not-found") ->
            "The Host cannot find this path. It may have been moved or deleted since the turn that produced it."
        // The read is capped at the deployment's page size, and the cap is a
        // refusal rather than a cut, so a very large file -- or one whose bytes
        // are a single enormous line -- arrives here with nothing read at all.
        // Measured: a 3 MiB one-line file fails with exactly this code.
        message.contains("too-large") ->
            "This file is larger than the Host will read in one page, so there is nothing to show here. " +
                "Open it on the host at the path above."
        else -> message
    }

    fun dismissPreview() {
        _state.update { it.copy(preview = null, previewLoading = null) }
    }

    /**
     * Start a new session, optionally inside one Workspace.
     *
     * The Host answers with the new id, so the app never guesses it: it opens
     * immediately and the follow stream supplies the (empty) transcript. The list
     * is refreshed in the background because the new session is `blank` until its
     * first turn, and a blank session is exactly the one the drawer should show
     * as current.
     */
    fun createSession(workspaceId: String? = null, onCreated: (String) -> Unit = {}) {
        val active = client ?: return
        scope.launch(Dispatchers.IO) {
            runCatching { active.createSession(workspaceId) }
                .onSuccess { sessionId ->
                    record("created session ${sessionId.take(20)}${workspaceId?.let { " in $it" } ?: ""}")
                    _state.update {
                        it.copy(
                            conversation = Conversation(
                                sessionId = sessionId,
                                title = "",
                                workspaceRoot = _state.value.workspaces
                                    .firstOrNull { view -> view.workspaceId == workspaceId }
                                    ?.path,
                            ),
                            fold = null,
                        )
                    }
                    onCreated(sessionId)
                    refreshSessions()
                    // A brand-new session has no selection of its own, so the
                    // picker needs the catalog to name the default it is running.
                    loadCatalog()
                    openFollow(sessionId, "")
                    openJobs(active, sessionId)
                }
                .onFailure { record("create session failed: ${it.message}") }
        }
    }

    fun closeSession() {
        followJob?.cancel()
        followJob = null
        jobsJob?.cancel()
        jobsJob = null
        _state.update { it.copy(conversation = null, fold = null) }
    }

    private fun openFollow(sessionId: String, title: String) {
        val active = client ?: return
        // Anything the outbox is still holding for this session gets its row back:
        // after a restart the entry survived but the transcript did not, and a
        // message on its way with nothing on screen is worse than one that says so.
        _state.update { current ->
            val live = current.conversation ?: return@update current
            val missing = current.outbox.filter { it.sessionId == sessionId }.map(::pendingRow)
                .filterNot { row -> live.items.any { it.key == row.key } }
            if (missing.isEmpty()) current else current.copy(conversation = live.copy(items = live.items + missing))
        }
        kickOutbox(active)
        followJob?.cancel()
        followJob = scope.launch(Dispatchers.IO) {
            try {
            active.follow(sessionId)
                .asHostStream("follow")
                .collect { frame -> reduce(sessionId, title, frame) }
            } catch (error: Throwable) {
                // Opening another session cancels this collector, and that is not
                // something to put on screen: it showed up as "g2 was cancelled"
                // in the middle of a conversation.
                if (error is kotlinx.coroutines.CancellationException) return@launch
                _state.update { current ->
                    val live = current.conversation ?: return@update current
                    current.copy(conversation = live.copy(error = error.message))
                }
            }
        }
    }

    /**
     * Fold one follow frame into the open conversation.
     *
     * The fold happens *before* `update`, not inside it: `MutableStateFlow.update`
     * re-runs its lambda whenever another writer wins the race, and a durable
     * splice is a delta -- applying one twice corrupts the inbox mirror, which is
     * what left a discarded steer waiting forever instead of saying so. The
     * lambda below only assigns what was computed once, so re-running it is
     * harmless.
     */
    private fun reduce(sessionId: String, title: String, frame: MuxFrame) {
        val before = _state.value
        val conversation = before.conversation ?: return
        if (conversation.sessionId != sessionId) return
        when (frame) {
            is MuxFrame.Item -> {
                // The fold itself is pure and lives in TranscriptFold.kt, so a
                // captured run of frames can be replayed against the real reducer
                // instead of against a copy of it. It carries what it learned
                // from the frames before this one.
                val next = before.folded(FollowCodec.decode(frame.value))
                next.fold?.let { folded -> _state.update { current -> current.withFolded(sessionId, folded) } }
            }
            is MuxFrame.End -> _state.update { current ->
                val live = current.conversation ?: return@update current
                if (live.sessionId != sessionId) current else current.copy(conversation = live.copy(running = false))
            }
            is MuxFrame.Failure -> _state.update { current ->
                val live = current.conversation ?: return@update current
                if (live.sessionId != sessionId) current
                else current.copy(conversation = live.copy(error = "${frame.code}: ${frame.message}"))
            }
        }
    }

    /** Load one older page and prepend it, keeping seq order and the paging cursor. */
    fun loadOlder() {
        val active = client ?: return
        val conversation = _state.value.conversation ?: return
        if (!conversation.hasMore || conversation.items.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            val oldest = conversation.items.minOfOrNull(::sequenceOf) ?: return@launch
            if (oldest == Long.MAX_VALUE) return@launch
            runCatching {
                active.pageOlder(
                    sessionId = conversation.sessionId,
                    throughSeq = conversation.throughSeq,
                    beforeSeq = oldest,
                )
            }.onSuccess { events ->
                _state.update { current ->
                    val live = current.conversation ?: return@update current
                    val merged = pairToolResults(
                        (live.items + events.mapNotNull { toItem(it, live.workspaceRoot) })
                            .associateBy { it.key }
                            .values
                            .sortedBy(::sequenceOf),
                    )
                    // throughSeq stays the newest bound; hasMore now describes
                    // whether another newer-than-`oldest` page exists behind us.
                    current.copy(conversation = live.copy(items = merged, hasMore = events.isNotEmpty()))
                }
            }
        }
    }


    fun cancel() {
        val active = client ?: return
        val conversation = _state.value.conversation ?: return
        scope.launch(Dispatchers.IO) { runCatching { active.cancel(conversation.sessionId) } }
    }
}

/**
 * Map a run of events to rows, including the per-turn usage rows.
 *
 * The usage row depends on a turn's assistant messages, which precede the
 * `turn/end` that closes it, so it cannot be produced one event at a time
 * without carrying the running total -- and a snapshot replayed on reconnect
 * (or on opening a session at all) is the common case, not the rare one. This
 * walks the run once, accumulates usage per turn, and appends the row at each
 * turn's end, which is the same result the live path produces.
 *
 * Pure, so the shape of a replayed history can be tested against a captured
 * run rather than only against a live Host.
 */


internal fun toItem(event: SessionEvent, workspaceRoot: String? = null): TranscriptItem? {
    // The session-log upload acknowledges its own delivery with
    // `session-log-deepseek/delivery-accepted` after *every* step, so falling
    // through to the activity row below draws one raw type name under every
    // message. Nothing in that namespace is conversation -- it is the transport
    // reporting on itself -- so it is matched as a namespace rather than as the
    // one name seen leaking, which is also how `docs/event-coverage.md` records
    // it.
    if (event.type.startsWith("session-log-deepseek/")) return null
    // A job's lifecycle is the same kind of record: since a 2026-10 Host update
    // the registry writes a `job/registered`/`job/settled` pair around *every*
    // tool call (foreground bash included), and the pair carries nothing the
    // reader cannot already see -- the card above it names the tool and its
    // arguments, and the roster is drawn from `job/list`. The Host's own
    // `SessionEventMap` documents both as "Log-only", so this is the log's
    // bookkeeping rather than a second rendering of the turn: over 120 sampled
    // sessions it was 21,028 rows, 28% of the whole transcript. Matched as a
    // namespace for the same reason as the upload watermark -- the registry's
    // lifecycle is bookkeeping whatever it calls its next record.
    if (event.type.startsWith("job/")) return null
    // `turn:<turn>:<seq>`: the turn is part of the key because the usage row
    // is placed under the last row of its turn, and the renderer draws a
    // stream of rows with no turn model of its own. A key of `seq-<n>` left
    // that lookup with nothing to read.
    val turn = (event.data as? JsonObject)?.get("turn")?.jsonPrimitive?.intOrNull
    val key = if (turn == null) "seq-${event.seq}" else "turn:$turn:${event.seq}"
    val text = event.text
    return when (event.type) {
        "user/message" -> when {
            // A `user/message` whose source is not the user is the harness or
            // another agent talking; only `kind == "user"` is a person typing.
            // The distinction is the source kind and not the plugin field,
            // because a relayed subagent message carries no plugin name.
            EventPayload.isHiddenSource(event) -> null
            EventPayload.isNotice(event) -> {
                val kind = EventPayload.sourceKind(event)
                val plugin = EventPayload.noticePlugin(event)
                TranscriptItem.Notice(
                    key = key,
                    label = noticeLabel(plugin, kind),
                    plugin = plugin,
                    sender = EventPayload.senderSessionId(event),
                    body = EventPayload.noticeSummary(event) ?: text,
                )
            }
            else -> {
                // A message may be only an attachment, so "no text" is not "no
                // row": the files the reader sent are the message.
                val attachments = EventPayload.attachmentsOf(event).map { attachment ->
                    MessageAttachment(
                        name = attachment.name?.takeIf { it.isNotBlank() } ?: "attachment",
                        mediaType = attachment.mediaType,
                        bytes = attachment.bytes,
                        attachmentId = attachment.attachmentId.takeIf { it.isNotBlank() },
                    )
                }
                if (text == null && attachments.isEmpty()) null
                else TranscriptItem.User(key, text ?: "", attachments)
            }
        }
        // An assistant message may carry only tool calls and no prose, which
        // is a normal step rather than a renderable reply.
        // A message with no text block carries only reasoning or tool calls,
        // which are steps rather than a reply. Rendering nothing is correct;
        // falling through printed the literal event name.
        "assistant/message" -> text?.let { TranscriptItem.Assistant(key, it, streaming = false) }
        // A turn that failed says so; a clean one is implied by the next
        // message and a row per turn would just be noise.
        "turn/end" -> EventPayload.turnOutcome(event)?.let { TranscriptItem.Note(key, it) }
        "todo/write" -> EventPayload.todoList(event)?.let { TranscriptItem.Todo(key, it) }
        "deliverables/presented" -> EventPayload.deliveredFiles(event)?.let {
            TranscriptItem.Deliverables(key, it, workspaceRoot)
        }
        // Model switches and session settings are facts about the session
        // rather than turns: one compact line each, no card.
        "model/selection" -> EventPayload.modelChoice(event)?.let { choice ->
            val effort = choice.effort?.let { " · $it" } ?: ""
            TranscriptItem.Note(key, "model: ${choice.provider}/${choice.model}$effort")
        }
        "agent-preset/selected" -> EventPayload.presetChoice(event)?.let {
            TranscriptItem.Note(key, "agent preset: $it")
        }
        // The goal lives outside the conversation and this client has no goal
        // bar, so the transcript is the only surface a reader can watch it on.
        "goal/change" -> EventPayload.goalChange(event)?.let { TranscriptItem.Note(key, it) }
        // A retry is a stall with a reason: without this line the reply just
        // stops arriving and nothing says the provider refused a request.
        "llm/retry" -> EventPayload.retryAttempt(event)?.let { TranscriptItem.Note(key, it) }
        // A command's own record of itself: what was asked, and what came of it.
        // Without these the reader saw nothing at all -- a command's reply is not
        // a message, so nothing else in the transcript would ever show it.
        "command/run" -> EventPayload.commandRun(event)?.let { TranscriptItem.Note(key, it) }
        "command/done" -> EventPayload.commandOutcome(event)?.let { TranscriptItem.Note(key, it) }
        "permission/preset", "sandbox/mode", "approval/policy",
        "compaction/start", "compaction/end",
        -> EventPayload.settingChange(event)?.let { (name, value) ->
            TranscriptItem.Note(key, "$name: $value")
        }
        // Rendering every step boundary and inbox splice buries the
        // conversation: one sampled turn produced hundreds of such rows
        // against 41 assistant messages.
        "turn/start", "step/start", "step/end", "agent/inbox/spliced",
        "request/header", "request/context",
        // Raw stream chunks: the message they assemble into is rendered, and
        // the seed marker carries nothing.
        "assistant/attempt", "session/end-seed", "session/title",
        "session/title-llm-request", "compaction/summary", "compaction/prune",
        // Machinery addressed to the model, not to the reader: the system prompt
        // itself (which the fallback below would otherwise drag in 400 characters
        // at a time), the tool-registry edits that tell the model a tool appeared
        // or vanished, the harness's own web-search request body, the marker that
        // a turn touched the workspace, and the subagent roster's bookkeeping --
        // the dock draws that roster from its own stream. Each of these said
        // nothing but its own type name.
        "system/message", "developer/message", "web/deepseek-search-llm-request",
        "workspace/changes", "subagent/catalog", "subagent/descriptor",
        "subagent/model-selection-policy",
        // The other half of a retry: the `llm/retry` line above it already said
        // that an attempt failed and another is on its way.
        "llm/retry-started",
        -> null
        "tool/call" -> EventPayload.toolCallOf(event)?.let { call ->
            TranscriptItem.ToolCall(
                key = key,
                callId = call.callId,
                name = call.name,
                arguments = call.arguments,
                rawArguments = call.rawArguments,
                result = null,
                status = TranscriptItem.ToolCall.Status.RUNNING,
            )
        } ?: TranscriptItem.Activity(key, event.label, event.detail)
        // tool/result must produce a row even though it is never rendered:
        // pairToolResults needs the row to fold into its call, and hiding it
        // here left every tool stuck at "running".
        "tool/result" -> {
            val result = EventPayload.toolResultOf(event)
            TranscriptItem.ToolResultRow(key, result?.toolCallId, result?.text, result?.isError ?: false)
        }
        else -> if (text != null) TranscriptItem.Activity(key, event.label, text.take(400))
        else TranscriptItem.Activity(key, event.label, event.detail)
    }
}

internal fun usageAwareItems(
    records: List<SessionEvent>,
    workspaceRoot: String? = null,
): List<TranscriptItem> {
    // The decision -- how much each turn cost and where the row goes -- is a
    // pure function over the raw wire objects (see `usageRowsFor`), so it can
    // be tested without a Host. This method only maps the surrounding rows.
    val wire = records.map { record ->
        buildJsonObject {
            put("seq", JsonPrimitive(record.seq))
            put("type", JsonPrimitive(record.type))
            put("data", record.data)
        }
    }
    val usageAfter = usageRowsFor(wire).groupBy({ it.first }, { it.second })
    val out = ArrayList<TranscriptItem>(records.size + 4)
    records.forEachIndexed { index, record ->
        toItem(record, workspaceRoot)?.let(out::add)
        usageAfter[index]?.forEach(out::add)
    }
    return out
}
