package org.yapyap.persistence

import app.cash.sqldelight.ColumnAdapter
import app.cash.sqldelight.EnumColumnAdapter
import app.cash.sqldelight.db.SqlDriver
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.ContentId
import org.yapyap.protocol.FileId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoleId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.SealKey
import org.yapyap.protocol.SpaceId
import org.yapyap.protocol.SyncId
import org.yapyap.protocol.TransferId
import org.yapyap.protocol.identity.EncryptionPublicKey
import org.yapyap.protocol.identity.OneTimePreKeyId
import org.yapyap.protocol.identity.SignedPreKeyId
import org.yapyap.protocol.identity.SigningPublicKey
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * Single shared dispatcher that confines all SQLDelight/SQLite access to a single thread.
 *
 * All repositories in the persistence package share one SQLDelight connection (created in
 * [DatabaseFactory.createConnection]), and JDBC connections are not thread-safe. Serializing every
 * DB call onto one thread matches SQLite's single-writer model and avoids `SQLITE_BUSY`/corruption
 * when operations are issued concurrently from many coroutines.
 */
internal val databaseDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)

internal interface DriverFactory {
    fun createDriver(): SqlDriver
}

internal class DatabaseFactory(
    private val driverFactory: DriverFactory,
    private val initializer: DatabaseInitializer = DatabaseInitializer(YapYapDatabase.Schema),
) {
    fun createConnection(): DatabaseConnection {
        val driver = driverFactory.createDriver()
        val created = initializer.initialize(driver)
        AppLog.info(
            component = LogComponent.DATABASE,
            event = LogEvent.DATABASE_INITIALIZED,
            message = "Database connection created",
        )

        return DatabaseConnection(
            database = YapYapDatabase.Companion(
                driver = driver,
                accountsAdapter = Accounts.Adapter(
                    statusAdapter = EnumColumnAdapter(),
                    roleAdapter = EnumColumnAdapter(),
                    account_idAdapter = AccountIdAdapter(),
                    account_pub_keyAdapter = SigningPublicKeyAdapter,
                ),
                devicesAdapter = Devices.Adapter(
                    device_typeAdapter = EnumColumnAdapter(),
                    device_idAdapter = PeerIdAdapter(),
                    account_idAdapter = AccountIdAdapter(),
                    statusAdapter = EnumColumnAdapter(),
                    signing_pub_keyAdapter = SigningPublicKeyAdapter,
                    encryption_pub_keyAdapter = EncryptionPublicKeyAdapter,
                ),
                device_servicesAdapter = Device_services.Adapter(
                    device_idAdapter = PeerIdAdapter(),
                ),
                device_push_targetsAdapter = Device_push_targets.Adapter(
                    device_idAdapter = PeerIdAdapter(),
                ),
                device_routesAdapter = Device_routes.Adapter(
                    device_idAdapter = PeerIdAdapter(),
                    last_seen_timestampAdapter = InstantEpochSecondsAdapter,
                ),
                dedupAdapter = Dedup.Adapter(
                    content_idAdapter = ContentIdAdapter(),
                    nack_reasonAdapter = EnumColumnAdapter(),
                    packet_idAdapter = UuidAdapter(),
                    received_atAdapter = InstantEpochSecondsAdapter,
                ),
                crypto_sessionsAdapter = Crypto_sessions.Adapter(
                    roleAdapter = EnumColumnAdapter(),
                    x3dh_modeAdapter = EnumColumnAdapter(),
                    statusAdapter = EnumColumnAdapter(),
                    peer_device_idAdapter = PeerIdAdapter(),
                    created_at_epoch_secondsAdapter = InstantEpochSecondsAdapter,
                    updated_at_epoch_secondsAdapter = InstantEpochSecondsAdapter,
                ),
                crypto_session_generationsAdapter = Crypto_session_generations.Adapter(
                    peer_device_idAdapter = PeerIdAdapter(),
                ),
                one_time_prekeysAdapter = One_time_prekeys.Adapter(
                    opk_idAdapter = OneTimePreKeyIdAdapter,
                    reserved_forAdapter = PeerIdAdapter(),
                    public_keyAdapter = EncryptionPublicKeyAdapter,
                    statusAdapter = EnumColumnAdapter(),
                    created_at_epoch_secondsAdapter = InstantEpochSecondsAdapter,
                ),
                peer_one_time_prekeysAdapter = Peer_one_time_prekeys.Adapter(
                    peer_device_idAdapter = PeerIdAdapter(),
                    opk_idAdapter = OneTimePreKeyIdAdapter,
                    public_keyAdapter = EncryptionPublicKeyAdapter,
                    received_at_epoch_secondsAdapter = InstantEpochSecondsAdapter,
                ),
                room_membersAdapter = Room_members.Adapter(
                    roleAdapter = EnumColumnAdapter(),
                    statusAdapter = EnumColumnAdapter(),
                    room_idAdapter = RoomIdAdapter(),
                    account_idAdapter = AccountIdAdapter(),
                    removal_node_idAdapter = MessageIdAdapter,
                    joined_timestampAdapter = InstantEpochSecondsAdapter,
                    cause_node_idAdapter = MessageIdAdapter,
                ),
                roomsAdapter = Rooms.Adapter(
                    typeAdapter = EnumColumnAdapter(),
                    room_idAdapter = RoomIdAdapter(),
                    space_idAdapter = SpaceIdAdapter,
                    join_policyAdapter = EnumColumnAdapter(),
                    settings_cause_node_idAdapter = MessageIdAdapter,
                ),
                room_relationsAdapter = Room_relations.Adapter(
                    room_idAdapter = RoomIdAdapter(),
                    requester_account_idAdapter = AccountIdAdapter(),
                    requested_atAdapter = InstantEpochSecondsAdapter,
                    cause_node_idAdapter = MessageIdAdapter,
                ),
                room_access_boundariesAdapter = Room_access_boundaries.Adapter(
                    room_idAdapter = RoomIdAdapter(),
                    account_idAdapter = AccountIdAdapter(),
                    boundary_node_idAdapter = MessageIdAdapter,
                ),
                space_roomsAdapter = Space_rooms.Adapter(
                    space_idAdapter = SpaceIdAdapter,
                    room_idAdapter = RoomIdAdapter(),
                    room_typeAdapter = EnumColumnAdapter(),
                ),
                space_room_accessAdapter = Space_room_access.Adapter(
                    space_idAdapter = SpaceIdAdapter,
                    room_idAdapter = RoomIdAdapter(),
                    role_idAdapter = RoleIdAdapter,
                ),
                space_rolesAdapter = Space_roles.Adapter(
                    space_idAdapter = SpaceIdAdapter,
                    role_idAdapter = RoleIdAdapter,
                ),
                role_assignmentsAdapter = Role_assignments.Adapter(
                    space_idAdapter = SpaceIdAdapter,
                    role_idAdapter = RoleIdAdapter,
                    account_idAdapter = AccountIdAdapter(),
                ),
                space_former_ownersAdapter = Space_former_owners.Adapter(
                    space_idAdapter = SpaceIdAdapter,
                    account_idAdapter = AccountIdAdapter(),
                ),
                space_offersAdapter = Space_offers.Adapter(
                    space_idAdapter = SpaceIdAdapter,
                    inviter_account_idAdapter = AccountIdAdapter(),
                    received_atAdapter = InstantEpochSecondsAdapter,
                ),
                messagesAdapter = Messages.Adapter(
                    payload_typeAdapter = EnumColumnAdapter(),
                    message_idAdapter = MessageIdAdapter,
                    room_idAdapter = RoomIdAdapter(),
                    created_at_epoch_secondsAdapter = InstantEpochSecondsAdapter,
                    verification_stateAdapter = EnumColumnAdapter(),
                    decode_stateAdapter = EnumColumnAdapter(),
                    author_device_idAdapter = PeerIdAdapter(),
                    sender_account_idAdapter = AccountIdAdapter(),
                    reply_toAdapter = MessageIdAdapter,
                    thread_rootAdapter = MessageIdAdapter,
                    mark_targetAdapter = MessageIdAdapter,
                    authorizationAdapter = EnumColumnAdapter(),
                ),
                message_reactionsAdapter = Message_reactions.Adapter(
                    room_idAdapter = RoomIdAdapter(),
                    target_idAdapter = MessageIdAdapter,
                    payload_typeAdapter = EnumColumnAdapter(),
                    author_account_idAdapter = AccountIdAdapter(),
                    winner_node_idAdapter = MessageIdAdapter,
                    opAdapter = EnumColumnAdapter(),
                ),
                message_attachmentsAdapter = Message_attachments.Adapter(
                    message_idAdapter = MessageIdAdapter,
                    file_idAdapter = FileIdAdapter(),
                ),
                causal_holdAdapter = Causal_hold.Adapter(
                    gap_idAdapter = UuidAdapter(),
                    missing_prev_idAdapter = MessageIdAdapter,
                    orphaned_message_idAdapter = MessageIdAdapter,
                    detected_timestampAdapter = InstantEpochSecondsAdapter,
                ),
                message_parentsAdapter = Message_parents.Adapter(
                    message_idAdapter = MessageIdAdapter,
                    parent_idAdapter = MessageIdAdapter,
                ),
                outboxAdapter = Outbox.Adapter(
                    packet_idAdapter = UuidAdapter(),
                    expires_atAdapter = InstantEpochSecondsAdapter,
                    last_attempt_atAdapter = InstantEpochSecondsAdapter,
                    next_retry_atAdapter = InstantEpochSecondsAdapter,
                    tag_idAdapter = UuidAdapter(),
                ),
                read_tipsAdapter = Read_tips.Adapter(
                    room_idAdapter = RoomIdAdapter(),
                    message_idAdapter = MessageIdAdapter,
                ),
                read_positionsAdapter = Read_positions.Adapter(room_idAdapter = RoomIdAdapter()),
                pending_syncsAdapter = Pending_syncs.Adapter(
                    sync_idAdapter = SyncIdAdapter,
                    room_idAdapter = RoomIdAdapter(),
                    target_message_idAdapter = MessageIdAdapter,
                ),
                message_deliveriesAdapter = Message_deliveries.Adapter(
                    message_idAdapter = MessageIdAdapter,
                    account_idAdapter = AccountIdAdapter(),
                    delivered_atAdapter = InstantEpochSecondsAdapter,
                ),
                sync_attemptsAdapter = Sync_attempts.Adapter(
                    sync_idAdapter = SyncIdAdapter,
                    next_attempt_atAdapter = InstantEpochSecondsAdapter,
                ),
                sync_declined_devicesAdapter = Sync_declined_devices.Adapter(
                    sync_idAdapter = SyncIdAdapter,
                    device_idAdapter = PeerIdAdapter(),
                ),
                signed_prekeysAdapter = Signed_prekeys.Adapter(
                    spk_idAdapter = SignedPreKeyIdAdapter,
                    public_keyAdapter = EncryptionPublicKeyAdapter,
                    device_idAdapter = PeerIdAdapter(),
                    statusAdapter = EnumColumnAdapter(),
                    created_at_epoch_secondsAdapter = InstantEpochSecondsAdapter,
                    activated_at_epoch_secondsAdapter = InstantEpochSecondsAdapter,
                    retired_at_epoch_secondsAdapter = InstantEpochSecondsAdapter,
                    published_at_epoch_secondsAdapter = InstantEpochSecondsAdapter,
                ),
                pending_sync_candidate_accountsAdapter = Pending_sync_candidate_accounts.Adapter(
                    sync_idAdapter = SyncIdAdapter,
                    account_idAdapter = AccountIdAdapter()
                ),
                file_descriptorsAdapter = File_descriptors.Adapter(
                    file_idAdapter = FileIdAdapter(),
                    storageAdapter = EnumColumnAdapter(),
                    statusAdapter = EnumColumnAdapter(),
                    created_atAdapter = InstantEpochSecondsAdapter,
                ),
                file_receivesAdapter = File_receives.Adapter(
                    file_idAdapter = FileIdAdapter(),
                    statusAdapter = EnumColumnAdapter(),
                    created_atAdapter = InstantEpochSecondsAdapter,
                    updated_atAdapter = InstantEpochSecondsAdapter,
                ),
                file_receive_chunksAdapter = File_receive_chunks.Adapter(
                    file_idAdapter = FileIdAdapter(),
                ),
                file_incoming_sealsAdapter = File_incoming_seals.Adapter(
                    seal_idAdapter = ContentIdAdapter(),
                    origin_deviceAdapter = PeerIdAdapter(),
                    file_idAdapter = FileIdAdapter(),
                    expires_atAdapter = InstantEpochSecondsAdapter,
                ),
                file_incoming_transfersAdapter = File_incoming_transfers.Adapter(
                    transfer_idAdapter = TransferIdAdapter(),
                    seal_idAdapter = ContentIdAdapter(),
                    sender_deviceAdapter = PeerIdAdapter(),
                    final_targetAdapter = PeerIdAdapter(),
                    expires_atAdapter = InstantEpochSecondsAdapter,
                ),
                file_sealsAdapter = File_seals.Adapter(
                    seal_idAdapter = ContentIdAdapter(),
                    file_idAdapter = FileIdAdapter(),
                    target_deviceAdapter = PeerIdAdapter(),
                    seal_keyAdapter = SealKeyAdapter(),
                    created_atAdapter = InstantEpochSecondsAdapter,
                    expires_atAdapter = InstantEpochSecondsAdapter,
                    deposited_atAdapter = InstantEpochSecondsAdapter,
                ),
                file_transfers_outAdapter = File_transfers_out.Adapter(
                    transfer_idAdapter = TransferIdAdapter(),
                    seal_idAdapter = ContentIdAdapter(),
                    source_transfer_idAdapter = TransferIdAdapter(),
                    peerAdapter = PeerIdAdapter(),
                    offer_packet_idAdapter = UuidAdapter(),
                    created_atAdapter = InstantEpochSecondsAdapter,
                    expires_atAdapter = InstantEpochSecondsAdapter,
                ),
                file_transfer_chunksAdapter = File_transfer_chunks.Adapter(
                    transfer_idAdapter = TransferIdAdapter(),
                    packet_idAdapter = UuidAdapter(),
                ),
                pending_file_pullsAdapter = Pending_file_pulls.Adapter(
                    file_idAdapter = FileIdAdapter(),
                    statusAdapter = EnumColumnAdapter(),
                    updated_atAdapter = InstantEpochSecondsAdapter,
                ),
                file_pull_attemptsAdapter = File_pull_attempts.Adapter(
                    file_idAdapter = FileIdAdapter(),
                    next_attempt_atAdapter = InstantEpochSecondsAdapter,
                    waiting_deviceAdapter = PeerIdAdapter(),
                    waiting_untilAdapter = InstantEpochSecondsAdapter,
                    request_packet_idAdapter = UuidAdapter(),
                ),
                file_pull_declined_devicesAdapter = File_pull_declined_devices.Adapter(
                    file_idAdapter = FileIdAdapter(),
                    device_idAdapter = PeerIdAdapter(),
                ),
                file_relay_sealsAdapter = File_relay_seals.Adapter(
                    transfer_idAdapter = TransferIdAdapter(),
                    stored_atAdapter = InstantEpochSecondsAdapter,
                ),
                file_relay_chunksAdapter = File_relay_chunks.Adapter(
                    transfer_idAdapter = TransferIdAdapter(),
                    stored_atAdapter = InstantEpochSecondsAdapter,
                ),
                metadata_entriesAdapter = Metadata_entries.Adapter(
                    subject_kindAdapter = EnumColumnAdapter(),
                    scope_room_idAdapter = RoomIdAdapter(),
                ),
                media_refsAdapter = Media_refs.Adapter(
                    subject_kindAdapter = EnumColumnAdapter(),
                    scope_room_idAdapter = RoomIdAdapter(),
                    file_idAdapter = FileIdAdapter(),
                ),
            ),
            driver = driver,
            created = created,
        )
    }
}

internal class UuidAdapter : ColumnAdapter<Uuid, String> {
    override fun decode(databaseValue: String): Uuid {
        return Uuid.parseHex(databaseValue)
    }

    override fun encode(value: Uuid): String {
        return value.toHexString()
    }

}

internal class TransferIdAdapter : ColumnAdapter<TransferId, String> {
    override fun decode(databaseValue: String): TransferId = TransferId(Uuid.parseHex(databaseValue))

    override fun encode(value: TransferId): String = value.value.toHexString()
}

internal object InstantEpochSecondsAdapter : ColumnAdapter<Instant, Long> {
    override fun decode(databaseValue: Long): Instant = Instant.fromEpochSeconds(databaseValue)
    override fun encode(value: Instant): Long = value.epochSeconds
}

internal object SigningPublicKeyAdapter : ColumnAdapter<SigningPublicKey, ByteArray> {
    override fun decode(databaseValue: ByteArray) = SigningPublicKey(databaseValue)
    override fun encode(value: SigningPublicKey) = value.bytes
}

internal object EncryptionPublicKeyAdapter : ColumnAdapter<EncryptionPublicKey, ByteArray> {
    override fun decode(databaseValue: ByteArray) = EncryptionPublicKey(databaseValue)
    override fun encode(value: EncryptionPublicKey) = value.bytes
}

internal object SignedPreKeyIdAdapter : ColumnAdapter<SignedPreKeyId, String> {
    override fun decode(databaseValue: String) = SignedPreKeyId(databaseValue)
    override fun encode(value: SignedPreKeyId) = value.value
}

internal object OneTimePreKeyIdAdapter : ColumnAdapter<OneTimePreKeyId, String> {
    override fun decode(databaseValue: String) = OneTimePreKeyId(databaseValue)
    override fun encode(value: OneTimePreKeyId) = value.value
}

internal object MessageIdAdapter : ColumnAdapter<MessageId, String> {
    override fun decode(databaseValue: String) = MessageId(Uuid.parseHex(databaseValue))
    override fun encode(value: MessageId) = value.value.toHexString()
}

internal object SyncIdAdapter : ColumnAdapter<SyncId, String> {
    override fun decode(databaseValue: String) = SyncId(Uuid.parseHex(databaseValue))
    override fun encode(value: SyncId) = value.value.toHexString()
}

internal class RoomIdAdapter : ColumnAdapter<RoomId, String> {
    override fun decode(databaseValue: String) = RoomId(Uuid.parseHex(databaseValue))
    override fun encode(value: RoomId) = value.value.toHexString()
}

/** A space is stored as its control room's id, the way [RoomIdAdapter] stores a room. */
internal object SpaceIdAdapter : ColumnAdapter<SpaceId, String> {
    override fun decode(databaseValue: String) = SpaceId(RoomId(Uuid.parseHex(databaseValue)))
    override fun encode(value: SpaceId) = value.roomId.value.toHexString()
}

internal object RoleIdAdapter : ColumnAdapter<RoleId, String> {
    override fun decode(databaseValue: String) = RoleId(Uuid.parseHex(databaseValue))
    override fun encode(value: RoleId) = value.value.toHexString()
}

internal class AccountIdAdapter : ColumnAdapter<AccountId, String> {
    override fun decode(databaseValue: String): AccountId {
        return AccountId(databaseValue)
    }

    override fun encode(value: AccountId): String {
        return value.id
    }
}

internal class PeerIdAdapter : ColumnAdapter<PeerId, String> {
    override fun decode(databaseValue: String): PeerId {
        return PeerId(databaseValue)
    }

    override fun encode(value: PeerId): String {
        return value.id
    }
}

internal class FileIdAdapter : ColumnAdapter<FileId, String> {
    override fun decode(databaseValue: String): FileId = FileId(databaseValue)
    override fun encode(value: FileId): String = value.value
}

internal class SealKeyAdapter : ColumnAdapter<SealKey, ByteArray> {
    override fun decode(databaseValue: ByteArray): SealKey = SealKey(databaseValue)
    override fun encode(value: SealKey): ByteArray = value.bytes
}

internal class ContentIdAdapter : ColumnAdapter<ContentId, ByteArray> {
    override fun decode(databaseValue: ByteArray): ContentId = ContentId(databaseValue)
    override fun encode(value: ContentId): ByteArray = value.bytes
}

internal data class DatabaseConnection(
    val database: YapYapDatabase,
    val driver: SqlDriver,
    /** The schema was created on this open: the store holds nothing from before. */
    val created: Boolean = false,
)
