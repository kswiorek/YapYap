package org.yapyap.crypto.store

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.yapyap.crypto.keys.KeySlot
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.protocol.ByteReader
import org.yapyap.protocol.ByteWriter
import org.yapyap.protocol.PeerId
import kotlin.time.Instant

/** Source of the active one-time bootstrap secret. Null when no session is active — the "not on-boarding" gate. */
internal fun interface BootstrapKeySource {
    suspend fun introKey(): ByteArray?
}

/** How far an onboarding got, kept so that a restart goes on from there. */
internal sealed interface BootstrapProgress {
    data object AwaitingIntro : BootstrapProgress

    /** Recovery only: our request to [target] is in the outbox, not yet acknowledged. */
    data class RequestSent(val target: PeerId) : BootstrapProgress

    /** Recovery only: the device we asked acknowledged our request; its intro is still to come. */
    data object RequestDelivered : BootstrapProgress

    /** The intro arrived; the global room is syncing. */
    data object Syncing : BootstrapProgress
}

/**
 * One-time secret, its absolute expiry deadline (boot-anchored: restarts keep the remaining budget, never a fresh
 * window) and how far the onboarding got.
 */
internal data class BootstrapSession(
    val secret: ByteArray,
    val deadline: Instant,
    val progress: BootstrapProgress = BootstrapProgress.AwaitingIntro,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other == null || other::class != this::class) return false
        other as BootstrapSession
        return deadline == other.deadline && progress == other.progress && secret.contentEquals(other.secret)
    }

    override fun hashCode(): Int = 31 * (31 * deadline.hashCode() + progress.hashCode()) + secret.contentHashCode()

    override fun toString(): String = "BootstrapSession(deadline=$deadline, progress=$progress, secret redacted)"
}

/**
 * This node's own onboarding session (newcomer only). [BootstrapKeySource] for the inbound
 * AEAD gate; null reads as "not on-boarding".
 *
 * Dumb persistence: many readers, one writer (the provider). Uncached keyring reads, like the
 * signing path; the whole session is one entry ([burn] deletes all of it, no drift states).
 * Missing/unreadable reads as null (gate closed); corrupt entries are repaired away.
 */
internal class BootstrapSessionStore(
    private val keyStore: KeyStore,
) : BootstrapKeySource {
    /** Keeps an [update] from writing back a session that was burned or changed after it was read. */
    private val writeLock = Mutex()

    override suspend fun introKey(): ByteArray? = session()?.secret

    /** The active session, or null when no onboarding is in flight. Corrupt entries are repaired. */
    suspend fun session(): BootstrapSession? {
        val raw = keyStore.getKey(SECRET_REF) ?: return null
        return decodeSession(raw) ?: run {
            AppLog.warn(
                component = LogComponent.DATABASE,
                event = LogEvent.ENVELOPE_DECODE_FAILED,
                message = "Dropped corrupt bootstrap session entry",
                fields = mapOf("size" to raw.size),
            )
            keyStore.deleteKey(SECRET_REF)
            null
        }
    }

    /**
     * Persist first: a rejected write propagates and no secret is held that wasn't durably kept.
     * @param deadline absolute expiry of the wait (the provider arms its timer against it).
     */
    suspend fun setActiveSecret(secret: ByteArray, deadline: Instant) {
        require(secret.isNotEmpty()) { "bootstrap secret must not be empty" }
        writeLock.withLock { keyStore.putKey(SECRET_REF, encodeSession(BootstrapSession(secret, deadline))) }
    }

    /** Replace the session with [change] of it, in one step. No-op without a session. */
    suspend fun update(change: (BootstrapSession) -> BootstrapSession) = writeLock.withLock {
        val current = session() ?: return@withLock
        val changed = change(current)
        if (changed != current) keyStore.putKey(SECRET_REF, encodeSession(changed))
    }

    /** Burn the secret (complete / timeout / cancel). */
    suspend fun burn() = writeLock.withLock {
        keyStore.deleteKey(SECRET_REF)
    }

    companion object {
        private val SECRET_REF = KeySlot.BootstrapSession

        /** Precedes a deadline and the secret: the layout up to v0.4.3, still read so an update keeps the session. */
        private val MAGIC_WITHOUT_PROGRESS = "YBBS".encodeToByteArray()

        /** Precedes a deadline in epoch milliseconds, the progress and the secret. */
        private val MAGIC = "YBB2".encodeToByteArray()

        private const val AWAITING_INTRO: Byte = 0
        private const val REQUEST_SENT: Byte = 1
        private const val REQUEST_DELIVERED: Byte = 2
        private const val SYNCING: Byte = 3

        internal fun encodeSession(session: BootstrapSession): ByteArray {
            val writer = ByteWriter(MAGIC.size + Long.SIZE_BYTES + 1 + session.secret.size)
            writer.writeBytes(MAGIC)
            writer.writeLong(session.deadline.toEpochMilliseconds())
            when (val progress = session.progress) {
                BootstrapProgress.AwaitingIntro -> writer.writeByte(AWAITING_INTRO)
                is BootstrapProgress.RequestSent -> {
                    writer.writeByte(REQUEST_SENT)
                    writer.writePeerId(progress.target)
                }

                BootstrapProgress.RequestDelivered -> writer.writeByte(REQUEST_DELIVERED)
                BootstrapProgress.Syncing -> writer.writeByte(SYNCING)
            }
            writer.writeBytes(session.secret)
            return writer.toByteArray()
        }

        internal fun decodeSession(raw: ByteArray): BootstrapSession? = try {
            val reader = ByteReader(raw)
            val magic = reader.readBytes(MAGIC.size)
            require(magic.contentEquals(MAGIC) || magic.contentEquals(MAGIC_WITHOUT_PROGRESS)) { "unknown layout" }
            val deadline = Instant.fromEpochMilliseconds(reader.readLong())
            val progress = if (magic.contentEquals(MAGIC)) readProgress(reader) else BootstrapProgress.AwaitingIntro
            require(reader.remaining > 0) { "no secret" }
            BootstrapSession(reader.readBytes(reader.remaining), deadline, progress)
        } catch (_: IllegalArgumentException) {
            null
        }

        private fun readProgress(reader: ByteReader): BootstrapProgress = when (val step = reader.readByte()) {
            AWAITING_INTRO -> BootstrapProgress.AwaitingIntro
            REQUEST_SENT -> BootstrapProgress.RequestSent(reader.readPeerId())
            REQUEST_DELIVERED -> BootstrapProgress.RequestDelivered
            SYNCING -> BootstrapProgress.Syncing
            else -> throw IllegalArgumentException("unknown progress $step")
        }
    }
}
