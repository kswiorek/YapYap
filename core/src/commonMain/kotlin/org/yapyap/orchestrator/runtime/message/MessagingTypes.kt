package org.yapyap.orchestrator.runtime.message

import kotlinx.coroutines.flow.StateFlow
import org.yapyap.orchestrator.file.FileSource
import org.yapyap.orchestrator.store.MessageCursor
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.DagPayloadType
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.CallChange
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.MediaSize
import org.yapyap.protocol.envelopes.MessageAttachment
import kotlin.time.Instant
import kotlin.uuid.Uuid

public sealed interface MessageDisplayItem {
    /** Stable identity used as a Compose list key and for targeted removal (e.g. on rejection). */
    public val messageId: MessageId
    public val accountId: AccountId
    public val timestamp: Instant

    /**
     * A message: its text and the files attached to it. [text] may be empty when the message only
     * carries files. Whether an attachment is on this device is not part of the message: read it
     * per file from `FileTransferService.fileState`.
     *
     * [replyTo] is the message this one quotes; read it with [MessagingService.getMessage], which
     * returns null when it is unknown here or not visible. [threadRoot] is set on a message inside
     * a thread, and [threadName] on the one that started it. [thread] is set on a room window's
     * message that has a thread: its reply count and latest activity. [reactions] are the message's reaction
     * keys in the order they first appeared, and [pinned] is whether an admin's pin currently holds on it; both
     * are filled in room and thread windows, [MessagingService.getMessage] and [MessagingService.pinned], and
     * left empty on search hits and previews.
     */
    public data class Text(
        override val messageId: MessageId,
        override val accountId: AccountId,
        override val timestamp: Instant,
        val text: String,
        val attachments: List<MessageAttachment>,
        val replyTo: MessageId? = null,
        val threadRoot: MessageId? = null,
        val threadName: String? = null,
        val thread: ThreadSummary? = null,
        val reactions: List<ReactionSummary> = emptyList(),
        val pinned: Boolean = false,
    ) : MessageDisplayItem

    /**
     * A message from a newer version of the app whose body this device cannot read yet. It is part of
     * the conversation (it has a sender and a time) but has no content to show; it becomes a [Text]
     * once an upgrade can read it.
     */
    public data class Unreadable(
        override val messageId: MessageId,
        override val accountId: AccountId,
        override val timestamp: Instant,
    ) : MessageDisplayItem

    public data class Gap(
        override val messageId: MessageId,
        override val accountId: AccountId,
        override val timestamp: Instant,
        val missingPrevIds: List<MessageId>,
    ) : MessageDisplayItem

    /**
     * One `Call` node of the room's call log (docs/modules/av/design.md §6): [device] of [accountId] joined or left
     * the room's call. [boundary] is the writer's view when it wrote the node: on a join, it saw nobody else
     * in the call (it started one); on a leave, it left nobody behind (the call ended). How the nodes read as
     * calls (grouping, durations, missed calls) is the GUI's; [RoomMessageWindow.calls] has all of a room's.
     * Only in a room's main chat: never in threads, previews, incoming events or search.
     */
    public data class Call(
        override val messageId: MessageId,
        override val accountId: AccountId,
        override val timestamp: Instant,
        val device: PeerId,
        val change: CallChange,
        val boundary: Boolean,
    ) : MessageDisplayItem {
        internal companion object {
            fun of(node: DagPayload.Call): Call = Call(
                messageId = node.messageId,
                accountId = node.senderAccountId,
                timestamp = node.createdAt,
                device = node.authorDeviceId,
                change = node.change,
                boundary = node.boundary,
            )
        }
    }

    public companion object {
        /**
         * Single displayability decision point: maps a payload to its GUI display item, or null when the payload
         * is not chat-transcript content (control-plane events). A call node is not a message: only a main chat
         * shows it, through [Call.of]. Exhaustive on purpose: a new payload type must be handled here explicitly.
         */
        internal fun of(payload: DagPayload): MessageDisplayItem? =
            when (payload) {
                is DagPayload.Text -> Text(
                    messageId = payload.messageId,
                    accountId = payload.senderAccountId,
                    timestamp = payload.createdAt,
                    text = payload.text,
                    attachments = payload.attachments,
                    replyTo = payload.replyTo,
                    threadRoot = payload.threadRoot,
                    threadName = payload.threadName,
                )

                // Only an unreadable TEXT is a placeholder in the transcript; any other opaque node is not content.
                is DagPayload.Opaque -> if (payload.payloadType == DagPayloadType.TEXT) {
                    Unreadable(
                        messageId = payload.messageId,
                        accountId = payload.senderAccountId,
                        timestamp = payload.createdAt,
                    )
                } else {
                    null
                }

                is DagPayload.Call,
                    // Marks are never transcript items; they are folded into their target's item later.
                is DagPayload.Reaction,
                is DagPayload.Pin,
                is DagPayload.GlobalEvent,
                is DagPayload.RoomEvent -> null
            }
    }
}

/**
 * How far something has gone through a room's history. [tips] cover those messages and everything before them; one may
 * name a message this device does not hold yet. [partial] tips cover the same except past [holes], the messages that
 * were missing then: a hole that arrives later, and what comes with it, is not covered. Positions come from
 * [MessagingService.unreadMessages]; a caller stores one as it is.
 */
public data class ReadPosition(
    val tips: Set<MessageId>,
    val partial: Set<MessageId>,
    val holes: Set<MessageId>,
) {
    public companion object {
        /** Covers nothing. */
        public val NOTHING: ReadPosition = ReadPosition(emptySet(), emptySet(), emptySet())
    }
}

/**
 * The unread messages of a room: how many, thread replies included, the [first] one in the main chat (null when all
 * are in threads), and the [last] one, thread replies included.
 */
public data class RoomUnread(val count: Int, val first: MessageId?, val last: MessageId)

/** Unread [messages], oldest first, and the [position] that covers them. */
public data class UnreadMessages(val messages: List<MessageDisplayItem>, val position: ReadPosition)

/**
 * One reaction key on a message: who reacted with it, in the order they did, and whether the local account
 * is among them.
 */
public data class ReactionSummary(
    val key: String,
    val accounts: List<AccountId>,
    val includesMe: Boolean,
)

/**
 * One result of [MessagingService.search]: the matching message, shown in [roomId]. Open the message in
 * context from [MessageDisplayItem.Text.threadRoot] (its thread) or the room's main chat.
 */
public data class MessageSearchHit(
    val roomId: RoomId,
    val item: MessageDisplayItem.Text,
)

/**
 * One page of [MessagingService.search], newest hit first. [next] continues the search after the last
 * hit, null when there is nothing more. [terms] finds the query's words in displayed text, by the same
 * rule the search matched with.
 */
public data class MessageSearchPage(
    val hits: List<MessageSearchHit>,
    val next: SearchCursor?,
    val terms: SearchTerms,
)

/** Where a search page ended: the last row's position, passed back to [MessagingService.search] as is. */
public class SearchCursor(createdAt: Instant, messageId: MessageId) {
    internal val position: MessageCursor = MessageCursor(createdAt, messageId)
}

/**
 * A thread in a room: [rootId] is the message it was started from (which may not be visible or
 * may not have arrived), [name] its title when the starter gave one, [replyCount] the visible
 * messages in it and [lastActivity] the newest one's time.
 */
public data class ThreadSummary(
    val rootId: MessageId,
    val name: String?,
    val replyCount: Int,
    val lastActivity: Instant,
)

public data class Message(
    val content: String,
    /**
     * Files to attach to this send. The messaging service imports each one (hashing into
     * the file store) and publishes the message with the resulting attachments — the GUI
     * never handles `fileId`s itself and issues no second call. Small files start pushing
     * on send; large files are pull-only and wait for the receiver to fetch.
     *
     * Sending with files is asynchronous (design §10): `sendMessage` checks the frame budget and
     * returns `Preparing` at once with a local send id; hashing runs afterwards and the message is
     * appended with the files that prepared (all refused appends nothing). Until then the GUI shows
     * a preparing item with per-file progress from `outgoingSends`.
     */
    val pickedFiles: List<PickedFile> = emptyList(),
    /** The message this one quotes, shown above it. */
    val replyTo: MessageId? = null,
    /**
     * The thread to post in, by the message it was started from. A message inside a thread names
     * its thread's root instead, so threads stay one level deep.
     */
    val threadRoot: MessageId? = null,
    /** The title of a new thread; only with [threadRoot]. At most [MessagingService.maxThreadNameChars]. */
    val threadName: String? = null,
)

/** A GUI-picked file to attach to a message send. */
public data class PickedFile(
    val fileName: String,
    val mimeType: String?,
    val source: FileSource,
    /**
     * Copy the file into the app's store (it survives the original moving) or only reference it.
     * The GUI owns the "keep a copy" checkbox and its default; the core takes the choice.
     */
    val keepCopy: Boolean,
    /** An image's or video's size as shown, read by the GUI, so receivers can lay it out before the file arrives. */
    val mediaSize: MediaSize? = null,
)

/**
 * The in-memory report of one send with files (design §10): present from `sendMessage` until the
 * GUI acknowledges it. [files] lists every picked file, including refused ones; [state] says
 * whether it is still hashing, landed, or failed. A restart loses the report.
 */
public data class OutgoingSend(
    public val sendId: Uuid,
    public val roomId: RoomId,
    public val content: String,
    public val files: List<OutgoingFile>,
    public val state: OutgoingSendState,
)

/** One picked file in an [OutgoingSend] report; [refusal] is set when this file was refused. */
public data class OutgoingFile(
    public val fileName: String,
    public val hashedBytes: Long,
    public val totalBytes: Long,
    public val refusal: SendRefusal?,
)

public sealed interface OutgoingSendState {
    public data object Preparing : OutgoingSendState

    /** The message landed; [OutgoingSend.files] still lists every file, refused ones with their refusal. */
    public data class Sent(public val messageId: MessageId) : OutgoingSendState

    /** Nothing landed: a send-level reason, or null when every file was refused. */
    public data class Failed(public val refusal: SendRefusal?) : OutgoingSendState
}

/**
 * "Something new in this room" signal, of the local account's messages too, carrying the policy-vetted
 * [MessageDisplayItem], unformatted — presentation (truncation, "sent a file"
 * labels) is the GUI's call. The emit path is gated on the renderable check
 * (docs/modules/room events.md §3, enforced in SQL), so hidden messages and
 * non-displayable payloads never ride this event; [org.yapyap.orchestrator.runtime.message.MessagingService.roomPreview]
 * remains the source of truth for initial population and re-pulls (e.g.
 * after a REJECTED drop).
 */
public data class MessageEvent(
    val roomId: RoomId,
    val senderAccountId: AccountId,
    val item: MessageDisplayItem,
)

/**
 * Latest *visible* message of a room (docs/modules/room events.md §3): the newest row
 * of the renderable page query — non-`REJECTED` and inside the removal boundary —
 * that maps to a [MessageDisplayItem]. Null when the room holds no visible message
 * (empty, pre-fold, or all-hidden).
 *
 * The item is carried unformatted: truncation, "sent a file" labels and any
 * other presentation decisions are GUI concerns.
 */
public data class RoomPreview(
    val messageId: MessageId,
    val senderAccountId: AccountId,
    val timestamp: Instant,
    val item: MessageDisplayItem,
)

/**
 * A paginated window into a room's messages (its main chat or one thread), oldest→newest. It is
 * either at the present (new messages are appended as they arrive) or opened around an older message
 * ([hasMoreNewer]), in which case newer messages are read with [loadNewer] and arrivals past the loaded
 * range are not shown until then. Created by [MessagingService.openRoom] / [MessagingService.openThread];
 * caller must [close] when done.
 */
public interface RoomMessageWindow {
    /** Current loaded messages (oldest→newest). Bind this to the GUI list. */
    public val displayItems: StateFlow<List<MessageDisplayItem>>

    /**
     * The room's whole call log (oldest→newest), loaded or not: reading a call takes the nodes around it,
     * which may lie outside [displayItems]. Empty for a thread.
     */
    public val calls: StateFlow<List<MessageDisplayItem.Call>>

    /** Whether older messages exist beyond the currently loaded window. */
    public val hasMoreOlder: StateFlow<Boolean>

    /** Whether newer messages exist beyond the currently loaded window: false while it is at the present. */
    public val hasMoreNewer: StateFlow<Boolean>

    /**
     * Load the next page of older messages (prepended to [displayItems]).
     * @return Number of messages loaded (0 means no more older messages).
     */
    public suspend fun loadOlder(pageSize: Int = 50): Int

    /**
     * Load the next page of newer messages (appended to [displayItems]); the window is at the present
     * again once a page comes back short.
     * @return Number of messages loaded (0 means none newer).
     */
    public suspend fun loadNewer(pageSize: Int = 50): Int

    /**
     * Reload the window around [anchor]: the anchor with up to half of [pageSize] messages on each side.
     * Null reloads the latest page (back to the present).
     * @return False when [anchor] is not a visible message of this window (another room or thread, unknown,
     * or hidden); the window is then left as it was.
     */
    public suspend fun jumpTo(anchor: MessageId?, pageSize: Int = 100): Boolean

    /** Release this window and unsubscribe from updates. */
    public suspend fun close()
}

/** Outcome of the GUI-facing text-send flow. Domain refusals are values;
 *  infrastructure failures (transport, storage) still throw. */
public sealed interface SendMessageResult {
    /** Appended to the room DAG and fanned out. [fanout] is a send-time
     *  reachability snapshot — advisory, never an error state. */
    public data class Sent(val fanout: FanoutReport) : SendMessageResult

    /**
     * Accepted, hashing in the background: the send's report is in `outgoingSends` until the GUI
     * acknowledges it. The GUI shows a preparing item meanwhile.
     */
    public data class Preparing(val sendId: Uuid) : SendMessageResult

    /** Refused before any write — nothing appended, nothing sent. */
    public data class Refused(val reason: SendRefusal) : SendMessageResult
}

public sealed interface SendRefusal {
    /** Local account holds a committed REMOVED row for the room. */
    public data object NotMember : SendRefusal

    /**
     * The text exceeds [MessagingService.maxTextMessageBytes], or the text plus the encoded
     * attachments exceed the message frame budget.
     */
    public data object TooLarge : SendRefusal

    /**
     * The local account lacks the room's access bit for this act: `WRITE` to send, `REACT` to react, `PIN` to
     * pin. Admins hold every bit, and an archived room masks all three for everyone.
     */
    public data object NotPermitted : SendRefusal

    /** Room frontier unchainable, or this device not yet confirmed by the global chain — still syncing. */
    public data object HistoryIncomplete : SendRefusal

    /** A picked file could not be read (missing, moved, or unreadable). */
    public data object FileUnreadable : SendRefusal

    /** Not enough space to import or receive the file. */
    public data object NoSpace : SendRefusal

    /**
     * A send with files failed after `sendMessage` returned (a storage or I/O error, not the
     * user's input). Seen on a file's [OutgoingFile.refusal] or as the send's
     * `OutgoingSendState.Failed` reason; retrying may work.
     */
    public data object SendFailed : SendRefusal
}

/**
 * [accountId] is now known to hold [messageId], one of the local account's messages in
 * [roomId] (see [MessagingService.deliveryUpdates]).
 */
public data class MessageDelivery(
    val roomId: RoomId,
    val messageId: MessageId,
    val accountId: AccountId,
)

/**
 * Reachability snapshot at send time, per *member account* (devices collapsed;
 * the orchestrator never deals in peer ids).
 *
 * The local account is excluded: own devices converge via the pull path
 * regardless, and the user's mental model of delivery is other members.
 *
 * [membersPullOnly] covers every no-live-push situation — deferred sessions,
 * no known devices, failed pushes — because in all of them the pull path
 * (ping frontiers + sync) is the delivery path. "Pending" would overpromise
 * for the no-devices case; the GUI may still render it as "pending sync".
 */
public data class FanoutReport(
    /** Other member accounts fanned out to. */
    val membersTotal: Int,
    /** Accounts with at least one device queued to the outbox now. */
    val membersQueued: Int,
    /** Accounts with no live push path — they pick the message up via sync. */
    val membersPullOnly: Int,
)
