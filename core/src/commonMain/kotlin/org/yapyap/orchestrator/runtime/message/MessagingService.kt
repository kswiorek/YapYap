package org.yapyap.orchestrator.runtime.message

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import kotlin.uuid.Uuid

public interface MessagingService {

    /** Max text length in bytes that [sendMessage] will accept. Derived from transport limits. */
    public val maxTextMessageBytes: Int

    /** Max length in characters of [Message.threadName]; a longer one is refused as [SendRefusal.TooLarge]. */
    public val maxThreadNameChars: Int

    public val incomingMessageEvents: Flow<IncomingMessageEvent>

    /** Rooms whose [pinned] list may have changed: a pin or unpin there was judged by the room fold. */
    public val pinsChanged: Flow<RoomId>

    /**
     * Accounts currently typing per room (roomId → typing accounts), derived from received
     * typing indicators with an idle timeout of ~2x the sender's announced cadence.
     * Backend for the GUI "typing…" display. The local account's own announcements
     * (e.g. from another device) are excluded.
     */
    public val typingState: StateFlow<Map<RoomId, Set<AccountId>>>

    /**
     * Member accounts newly known to hold one of the local account's messages. Learned from
     * push-path ACKs and from ping frontiers (which also cover relay and sync delivery), so
     * it can lag behind the actual arrival; there is no "failed" — only "not known yet".
     */
    public val deliveryUpdates: Flow<MessageDelivery>

    /** Member accounts known to hold [messageId] so far (the local account is never included). */
    public suspend fun deliveredTo(messageId: MessageId): Set<AccountId>

    /** Outbound: append to local DAG (refused up front on policy violations),
     *  then fan out to room members. The message is durable once [SendMessageResult.Sent] returns.
     *
     *  With files the send is asynchronous (design §10): the frame budget is checked and a
     *  [SendMessageResult.Preparing] with a local send id returns at once; hashing runs
     *  afterwards; the message lands with the files that prepared, and nothing lands when every
     *  file is refused. Watch [outgoingSends] for per-file progress; [acknowledgeSend] removes a
     *  report (cancelling one still preparing).
     */
    public suspend fun sendMessage(roomId: RoomId, message: Message): SendMessageResult

    /** Reports of file sends, keyed by send id, until the GUI acknowledges each one. */
    public val outgoingSends: StateFlow<Map<Uuid, OutgoingSend>>

    /**
     * Removes [sendId]'s report. While it is still preparing, cancels its hash and releases its
     * partial copies. Idempotent.
     */
    public suspend fun acknowledgeSend(sendId: Uuid)

    /**
     * Adds ([add]) or removes the local account's [key] reaction on [target]. Appends on every call (the GUI
     * debounces). [key] must not be blank (a caller bug, thrown); one over 64 UTF-8 bytes is refused as TooLarge.
     */
    public suspend fun react(roomId: RoomId, target: MessageId, key: String, add: Boolean): Outcome<SendRefusal>

    /** Pins or unpins [target]; only an admin's pin counts (the room fold judges it). */
    public suspend fun pin(roomId: RoomId, target: MessageId, add: Boolean): Outcome<SendRefusal>

    /** The room's pinned messages, oldest pin first; only messages visible here. */
    public suspend fun pinned(roomId: RoomId): List<MessageDisplayItem>

    /**
     * Lookup of a single message by id, mapped to its GUI display item: a reply's quoted message,
     * a thread's root. Null when it is unknown here, not displayable, or hidden by the room's
     * render policy (docs/modules/room events.md §3).
     */
    public suspend fun getMessage(messageId: MessageId): MessageDisplayItem?

    /**
     * Open a room for viewing. Returns a paginated window of the room's main chat: messages inside
     * a thread are left out, and a message a thread was started from carries its
     * [MessageDisplayItem.Text.thread] summary, kept current as the thread grows. With an [anchor]
     * the window opens around that message (see [RoomMessageWindow.jumpTo]); without one, or when the
     * anchor is not a visible message of the main chat, it opens at the latest messages.
     * Caller must call [RoomMessageWindow.close] when navigating away.
     */
    public suspend fun openRoom(roomId: RoomId, initialPageSize: Int = 100, anchor: MessageId? = null): RoomMessageWindow

    /**
     * Open one thread of [roomId] for viewing: a paginated window of the messages posted in the
     * thread started from [threadRoot], without the root itself (read it with [getMessage]). [anchor]
     * works as in [openRoom], over the thread's messages. Each thread can be open once at a time, next
     * to the room's own window. Caller must call [RoomMessageWindow.close] when navigating away.
     */
    public suspend fun openThread(
        roomId: RoomId,
        threadRoot: MessageId,
        initialPageSize: Int = 100,
        anchor: MessageId? = null,
    ): RoomMessageWindow

    /** The threads of [roomId], latest activity first (the GUI re-reads on [incomingMessageEvents]). */
    public suspend fun threads(roomId: RoomId): List<ThreadSummary>

    /**
     * Full-text search over the text, thread names and attachment file names of every message the local
     * account may see: all rooms, or only [roomId]. [query] is plain user input, never a query language:
     * it is cut into words, each matched as a word prefix (`zol` finds `żółw`; diacritics and case are
     * ignored) and all of them must match. Newest first, one page of at most [limit] hits; pass the
     * page's [MessageSearchPage.next] as [after] for the next one. Same render policy as the room windows
     * (docs/modules/room events.md §3), so a hidden message is never a hit. Empty for input without a letter or
     * digit. [limit] must be in `1..200` (else [IllegalArgumentException]); only the first 16 words of
     * [query] count.
     */
    public suspend fun search(
        query: String,
        roomId: RoomId? = null,
        after: SearchCursor? = null,
        limit: Int = 50,
    ): MessageSearchPage

    /**
     * Latest visible message of [roomId] for the room list (docs/modules/room events.md
     * §3): walks newest→oldest over one page and returns the first non-`REJECTED`
     * displayable message whose author passes the render policy. Null when no
     * visible message exists (empty room, pre-fold room, deferred authors,
     * all-hidden). The returned item is unformatted — the GUI decides how to
     * render it. The GUI re-pulls this on [incomingMessageEvents]; the event
     * itself carries no content, so hidden messages never leak through the
     * preview path.
     */
    public suspend fun roomPreview(roomId: RoomId, scanLimit: Int = 100): RoomPreview?

    /**
     * Start/stop announcing that the local user is typing in [roomId]. While active, the
     * service announces to the room's members every
     * `typingIndicatorInterval`. The GUI calls this on typing-state
     * changes (e.g. first keystroke after an idle pause / idle timeout); announcements are
     * periodic heartbeats, so there is no explicit "stopped typing" wire message.
     */
    public suspend fun setTyping(roomId: RoomId, isTyping: Boolean)

    /**
     * The rooms with unread messages: messages other accounts sent that the account has not seen on any of its devices.
     * Null until they were counted after the start.
     */
    public val unread: StateFlow<Map<RoomId, RoomUnread>?>

    /** Marks everything [roomId] holds now as read, and tells the account's other devices. */
    public suspend fun markRead(roomId: RoomId)

    /** The messages of [roomId] that are unread and that [beyond] does not cover either. */
    public suspend fun unreadMessages(roomId: RoomId, beyond: ReadPosition = ReadPosition.NOTHING): UnreadMessages

    /**
     * The rooms whose newest messages this device knows of and is still fetching. A room that only misses older ones
     * is not listed: its chat shows a [MessageDisplayItem.Gap] there.
     */
    public val missingNewest: StateFlow<Set<RoomId>>
}
