package org.yapyap.orchestrator.runtime.message

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import kotlin.uuid.Uuid

public interface MessagingService {

    /** Max text length in bytes that [sendMessage] will accept. Derived from transport limits. */
    public val maxTextMessageBytes: Int

    public val incomingMessageEvents: Flow<IncomingMessageEvent>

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

    /** Lookup of a single message by id, mapped to its GUI display item (null when unknown or not displayable). */
    public suspend fun getMessage(messageId: MessageId): MessageDisplayItem?

    /**
     * Open a room for viewing. Returns a paginated window.
     * Caller must call [RoomMessageWindow.close] when navigating away.
     */
    public suspend fun openRoom(roomId: RoomId, initialPageSize: Int = 100): RoomMessageWindow

    /**
     * Latest visible message of [roomId] for the room list (docs/room events.md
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
}
