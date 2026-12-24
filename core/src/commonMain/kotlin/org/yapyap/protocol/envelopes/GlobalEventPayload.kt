package org.yapyap.protocol.envelopes

import org.yapyap.protocol.AccountId
import org.yapyap.protocol.ByteReader
import org.yapyap.protocol.ByteWriter
import org.yapyap.protocol.DagPayloadType
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.TorEndpoint

/**
 * Typed global control event carried inside [DagPayload.GlobalEvent.eventBytes].
 *
 * Two-level dispatch mirrors BinaryEnvelope → BootstrapHeader → BootstrapPayload:
 * [DagPayloadType.GLOBAL_EVENT] selects the DAG node type, [GlobalEventKind] selects the event.
 *
 * Signature layering (see docs/modules/global events.md §1.5) — three signatures, three jobs:
 *  - node-level [DagPayload.authorSignature]: INSERTION authorization (the author device must
 *    be known + ACTIVE in fold state at that position);
 *  - [AddDevice.keySignature]: BINDING authorization (the target account consents to the device
 *    keys), produced over [accountSignedDeviceBindingBytes];
 *  - envelope-level signature: transport integrity only.
 * The node header's `senderAccountId`/`authorDeviceId` identify the INSERTER; [AddDevice.accountId]
 * identifies the TARGET account. Never conflate them.
 *
 * A kind byte this version does not know decodes to [Unknown] instead of failing. Every known
 * body ends in an optional [WireExtensions] block, left out when empty.
 */
internal sealed interface GlobalEventPayload {
    fun encode(): ByteArray

    /**
     * Publishes an account (its signing pub key + display name) to the mesh. An account with no
     * devices is inert — it becomes operational only when a paired [AddDevice] lands.
     *
     * The genesis variant is structural, not a flag: the AddAccount whose DAG node has
     * `prevId == null` is owner by definition (§3) and its pub key is the network's trust root.
     *
     * [accountId] is derivable from [accountSigningPublicKey] (`accountIdFromPublicKey`); it is
     * carried explicitly for decode-time readability and asserted by the fold.
     */
    data class AddAccount(
        val accountId: AccountId,
        val accountSigningPublicKey: ByteArray,
        val displayName: String,
        /** Fields from a newer writer that this version does not know, kept so the event encodes back unchanged. */
        val unknownExtensions: List<WireExtension> = emptyList(),
    ) : GlobalEventPayload {
        val kind: GlobalEventKind = GlobalEventKind.ADD_ACCOUNT

        init {
            require(accountSigningPublicKey.isNotEmpty()) { "accountSigningPublicKey must not be empty" }
            require(displayName.isNotEmpty()) { "displayName must not be empty" }
        }

        override fun encode(): ByteArray {
            val writer = ByteWriter(64 + displayName.length)
            writer.writeByte(kind.wireValue)
            writer.writeString(accountId.id)
            writer.writeByteArray(accountSigningPublicKey)
            writer.writeString(displayName)
            WireExtensions.writeTrailing(writer, emptyList(), unknownExtensions)
            return writer.toByteArray()
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other == null || this::class != other::class) return false
            other as AddAccount
            return kind == other.kind &&
                    accountId == other.accountId &&
                    accountSigningPublicKey.contentEquals(other.accountSigningPublicKey) &&
                    displayName == other.displayName &&
                    unknownExtensions == other.unknownExtensions
        }

        override fun hashCode(): Int {
            var result = kind.hashCode()
            result = 31 * result + accountId.hashCode()
            result = 31 * result + accountSigningPublicKey.contentHashCode()
            result = 31 * result + displayName.hashCode()
            result = 31 * result + unknownExtensions.hashCode()
            return result
        }

        companion object {
            fun decode(bytes: ByteArray): AddAccount {
                val reader = ByteReader(bytes)
                require(reader.readByte() == GlobalEventKind.ADD_ACCOUNT.wireValue) {
                    "Expected ADD_ACCOUNT event kind"
                }
                val accountId = AccountId(reader.readString())
                val accountSigningPublicKey = reader.readByteArray()
                val displayName = reader.readString()
                val unknownExtensions = WireExtensions.readTrailing(reader)
                reader.requireFullyRead()
                return AddAccount(accountId, accountSigningPublicKey, displayName, unknownExtensions)
            }
        }
    }

    /**
     * Binds a device to [accountId] (the TARGET account — the inserter is in the node header).
     * Valid iff (fold state at that position):
     *  1. the inserter's account == [accountId] (own-device add; [keySignature] is absent — a
     *     sibling device does not hold the account private key), OR
     *  2. [accountId] was absent before an AddAccount([accountId]) by the same inserter earlier
     *     in canonical order, AND [keySignature] verifies under that AddAccount's pub key
     *     (new-account onboarding), OR
     *  3. [accountId] exists and is ACTIVE, AND [keySignature] verifies under its pub key
     *     (recovery relay; also covers the genesis self-introduction where the inserter IS the
     *     added device and its key resolves from this very event).
     */
    data class AddDevice(
        val accountId: AccountId,
        val deviceId: PeerId,
        val signingPublicKey: ByteArray,
        val encryptionPublicKey: ByteArray,
        val torEndpoint: TorEndpoint,
        val deviceType: DeviceType,
        /** Target account key over [accountSignedDeviceBindingBytes] — the binding consent.
         *  Absent only for branch-1 own-device adds (see above). */
        val keySignature: ByteArray?,
        /**
         * The added device's current signed prekey (id + public key + device-key signature
         * over the public key). Lets any member initiate E2EE to the device straight from
         * the fold, without a prior intro carrying the SPK. All three are present or all
         * absent; a present-but-invalid signature fails the add like a bad binding.
         */
        val signedPreKeyId: String? = null,
        val signedPreKeyPublicKey: ByteArray? = null,
        val signedPreKeySignature: ByteArray? = null,
        /** Fields from a newer writer that this version does not know, kept so the event encodes back unchanged. */
        val unknownExtensions: List<WireExtension> = emptyList(),
    ) : GlobalEventPayload {
        val kind: GlobalEventKind = GlobalEventKind.ADD_DEVICE

        init {
            require(signingPublicKey.isNotEmpty()) { "signingPublicKey must not be empty" }
            require(encryptionPublicKey.isNotEmpty()) { "encryptionPublicKey must not be empty" }
            require(torEndpoint.onionAddress.isNotBlank()) { "torEndpoint.onionAddress must not be blank" }
            if (keySignature != null) {
                require(keySignature.isNotEmpty()) { "keySignature must not be empty" }
            }
            val spkCount = listOf(
                signedPreKeyId,
                signedPreKeyPublicKey?.takeIf { it.isNotEmpty() },
                signedPreKeySignature?.takeIf { it.isNotEmpty() },
            ).count { it != null }
            require(spkCount == 0 || spkCount == 3) {
                "signed prekey id, public key and signature must be all present or all absent"
            }
            if (signedPreKeyId != null) {
                require(signedPreKeyId.isNotBlank()) { "signedPreKeyId must not be blank" }
            }
        }

        /**
         * Canonical bytes the fold recomputes and verifies [keySignature] against.
         * Only valid for branches 2/3, which always carry a signature.
         */
        fun bindingBytes(): ByteArray = accountSignedDeviceBindingBytes(
            accountId = accountId,
            deviceId = deviceId,
            signingPublicKey = signingPublicKey,
            encryptionPublicKey = encryptionPublicKey,
            torEndpoint = torEndpoint,
            deviceType = deviceType,
        )

        override fun encode(): ByteArray {
            val writer = ByteWriter(128 + torEndpoint.onionAddress.length)
            writer.writeByte(kind.wireValue)
            writer.writeString(accountId.id)
            writer.writePeerId(deviceId)
            writer.writeByteArray(signingPublicKey)
            writer.writeByteArray(encryptionPublicKey)
            writer.writeString(torEndpoint.onionAddress)
            writer.writeInt(torEndpoint.port)
            writer.writeByte(deviceType.wireValue)
            writer.writeNullableByteArray(keySignature)
            writer.writeNullableString(signedPreKeyId)
            writer.writeNullableByteArray(signedPreKeyPublicKey)
            writer.writeNullableByteArray(signedPreKeySignature)
            WireExtensions.writeTrailing(writer, emptyList(), unknownExtensions)
            return writer.toByteArray()
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other == null || this::class != other::class) return false
            other as AddDevice
            return kind == other.kind &&
                    accountId == other.accountId &&
                    deviceId == other.deviceId &&
                    signingPublicKey.contentEquals(other.signingPublicKey) &&
                    encryptionPublicKey.contentEquals(other.encryptionPublicKey) &&
                    torEndpoint == other.torEndpoint &&
                    deviceType == other.deviceType &&
                    keySignature.contentEquals(other.keySignature) &&
                    signedPreKeyId == other.signedPreKeyId &&
                    signedPreKeyPublicKey.contentEquals(other.signedPreKeyPublicKey) &&
                    signedPreKeySignature.contentEquals(other.signedPreKeySignature) &&
                    unknownExtensions == other.unknownExtensions
        }

        override fun hashCode(): Int {
            var result = kind.hashCode()
            result = 31 * result + accountId.hashCode()
            result = 31 * result + deviceId.hashCode()
            result = 31 * result + signingPublicKey.contentHashCode()
            result = 31 * result + encryptionPublicKey.contentHashCode()
            result = 31 * result + torEndpoint.hashCode()
            result = 31 * result + deviceType.hashCode()
            result = 31 * result + keySignature.contentHashCode()
            result = 31 * result + (signedPreKeyId?.hashCode() ?: 0)
            result = 31 * result + (signedPreKeyPublicKey?.contentHashCode() ?: 0)
            result = 31 * result + (signedPreKeySignature?.contentHashCode() ?: 0)
            result = 31 * result + unknownExtensions.hashCode()
            return result
        }

        companion object {
            fun decode(bytes: ByteArray): AddDevice {
                val reader = ByteReader(bytes)
                require(reader.readByte() == GlobalEventKind.ADD_DEVICE.wireValue) {
                    "Expected ADD_DEVICE event kind"
                }
                val accountId = AccountId(reader.readString())
                val deviceId = reader.readPeerId()
                val signingPublicKey = reader.readByteArray()
                val encryptionPublicKey = reader.readByteArray()
                val onionAddress = reader.readString()
                val port = reader.readInt()
                val deviceType = DeviceType.fromWireValue(reader.readByte())
                val keySignature = reader.readNullableByteArray()
                val signedPreKeyId = reader.readNullableString()
                val signedPreKeyPublicKey = reader.readNullableByteArray()
                val signedPreKeySignature = reader.readNullableByteArray()
                val unknownExtensions = WireExtensions.readTrailing(reader)
                reader.requireFullyRead()
                return AddDevice(
                    accountId = accountId,
                    deviceId = deviceId,
                    signingPublicKey = signingPublicKey,
                    encryptionPublicKey = encryptionPublicKey,
                    torEndpoint = TorEndpoint(onionAddress, port),
                    deviceType = deviceType,
                    keySignature = keySignature,
                    signedPreKeyId = signedPreKeyId,
                    signedPreKeyPublicKey = signedPreKeyPublicKey,
                    signedPreKeySignature = signedPreKeySignature,
                    unknownExtensions = unknownExtensions,
                )
            }
        }
    }

    /**
     * Grants admin to [targetAccountId]. Valid iff the inserter's account has an admin role
     * (ADMIN or OWNER) at that fold position. Admin status is derived from the log — never
     * a field of [AddAccount].
     */
    data class GrantAdmin(
        val targetAccountId: AccountId,
        /** Fields from a newer writer that this version does not know, kept so the event encodes back unchanged. */
        val unknownExtensions: List<WireExtension> = emptyList(),
    ) : GlobalEventPayload {
        val kind: GlobalEventKind = GlobalEventKind.GRANT_ADMIN

        override fun encode(): ByteArray {
            val writer = ByteWriter(64)
            writer.writeByte(kind.wireValue)
            writer.writeString(targetAccountId.id)
            WireExtensions.writeTrailing(writer, emptyList(), unknownExtensions)
            return writer.toByteArray()
        }

        companion object {
            fun decode(bytes: ByteArray): GrantAdmin {
                val reader = ByteReader(bytes)
                require(reader.readByte() == GlobalEventKind.GRANT_ADMIN.wireValue) {
                    "Expected GRANT_ADMIN event kind"
                }
                val targetAccountId = AccountId(reader.readString())
                val unknownExtensions = WireExtensions.readTrailing(reader)
                reader.requireFullyRead()
                return GrantAdmin(targetAccountId, unknownExtensions)
            }
        }
    }

    /** Revokes admin from [targetAccountId]; same authorization as [GrantAdmin]. */
    data class RemoveAdmin(
        val targetAccountId: AccountId,
        /** Fields from a newer writer that this version does not know, kept so the event encodes back unchanged. */
        val unknownExtensions: List<WireExtension> = emptyList(),
    ) : GlobalEventPayload {
        val kind: GlobalEventKind = GlobalEventKind.REMOVE_ADMIN

        override fun encode(): ByteArray {
            val writer = ByteWriter(64)
            writer.writeByte(kind.wireValue)
            writer.writeString(targetAccountId.id)
            WireExtensions.writeTrailing(writer, emptyList(), unknownExtensions)
            return writer.toByteArray()
        }

        companion object {
            fun decode(bytes: ByteArray): RemoveAdmin {
                val reader = ByteReader(bytes)
                require(reader.readByte() == GlobalEventKind.REMOVE_ADMIN.wireValue) {
                    "Expected REMOVE_ADMIN event kind"
                }
                val targetAccountId = AccountId(reader.readString())
                val unknownExtensions = WireExtensions.readTrailing(reader)
                reader.requireFullyRead()
                return RemoveAdmin(targetAccountId, unknownExtensions)
            }
        }
    }

    /**
     * Removes [targetAccountId] and all its devices (status flip to tombstone, never row
     * deletion — the keys must stay resolvable for historical verification). Valid iff the
     * inserter's account has an admin role at that fold position, OR the inserter belongs to
     * [targetAccountId] (own-account removal; non-admins can remove their own account).
     *
     * [successorAccountId] is the owner handover (§3): the owner's own removal carrying a
     * successor transfers OWNER (+ admin) to the successor atomically in the same event.
     * The field is owner-only — any other `RemoveAccount` carrying one is ignored whole
     * (no smuggling) — and the successor must be ACTIVE with at least one ACTIVE device
     * at that fold position, else the whole event (removal included) is ignored.
     */
    data class RemoveAccount(
        val targetAccountId: AccountId,
        val successorAccountId: AccountId? = null,
        /** Fields from a newer writer that this version does not know, kept so the event encodes back unchanged. */
        val unknownExtensions: List<WireExtension> = emptyList(),
    ) : GlobalEventPayload {
        val kind: GlobalEventKind = GlobalEventKind.REMOVE_ACCOUNT

        override fun encode(): ByteArray {
            val writer = ByteWriter(64 + (successorAccountId?.id?.length ?: 0))
            writer.writeByte(kind.wireValue)
            writer.writeString(targetAccountId.id)
            writer.writeNullableString(successorAccountId?.id)
            WireExtensions.writeTrailing(writer, emptyList(), unknownExtensions)
            return writer.toByteArray()
        }

        companion object {
            fun decode(bytes: ByteArray): RemoveAccount {
                val reader = ByteReader(bytes)
                require(reader.readByte() == GlobalEventKind.REMOVE_ACCOUNT.wireValue) {
                    "Expected REMOVE_ACCOUNT event kind"
                }
                val targetAccountId = AccountId(reader.readString())
                val successorAccountId = reader.readNullableString()?.let { AccountId(it) }
                val unknownExtensions = WireExtensions.readTrailing(reader)
                reader.requireFullyRead()
                return RemoveAccount(targetAccountId, successorAccountId, unknownExtensions)
            }
        }
    }

    /**
     * Removes [targetDeviceId] (status flip to tombstone). Valid iff the inserter's account
     * has an admin role at that fold position — except against the OWNER's devices, which
     * admins cannot remove (the owner's repair path; §3) — OR the inserter belongs to the
     * target device's account (own-device removal, OWNER included).
     * Re-adding after removal requires a fresh key set (new device id) — removal is a ban.
     */
    data class RemoveDevice(
        val targetDeviceId: PeerId,
        /** Fields from a newer writer that this version does not know, kept so the event encodes back unchanged. */
        val unknownExtensions: List<WireExtension> = emptyList(),
    ) : GlobalEventPayload {
        val kind: GlobalEventKind = GlobalEventKind.REMOVE_DEVICE

        override fun encode(): ByteArray {
            val writer = ByteWriter(1 + 66)
            writer.writeByte(kind.wireValue)
            writer.writePeerId(targetDeviceId)
            WireExtensions.writeTrailing(writer, emptyList(), unknownExtensions)
            return writer.toByteArray()
        }

        companion object {
            fun decode(bytes: ByteArray): RemoveDevice {
                val reader = ByteReader(bytes)
                require(reader.readByte() == GlobalEventKind.REMOVE_DEVICE.wireValue) {
                    "Expected REMOVE_DEVICE event kind"
                }
                val targetDeviceId = reader.readPeerId()
                val unknownExtensions = WireExtensions.readTrailing(reader)
                reader.requireFullyRead()
                return RemoveDevice(targetDeviceId, unknownExtensions)
            }
        }
    }

    /**
     * Rotates the author device's signed prekey (docs/modules/e2ee.md "SPK rotation"). The author IS the
     * subject — no target field. Valid iff the author device is ACTIVE and unsealed at that fold
     * position and [signature] (the device signing key over [publicKey], the layout provisioning
     * signs) verifies. The last valid one in canonical order is the device's current SPK; the
     * SPK id is not carried, it derives from [publicKey].
     */
    data class SetSignedPreKey(
        val publicKey: ByteArray,
        val signature: ByteArray,
        /** Fields from a newer writer that this version does not know, kept so the event encodes back unchanged. */
        val unknownExtensions: List<WireExtension> = emptyList(),
    ) : GlobalEventPayload {
        val kind: GlobalEventKind = GlobalEventKind.SET_SIGNED_PRE_KEY

        init {
            require(publicKey.size in 1..MAX_KEY_BYTES) { "publicKey size ${publicKey.size} out of range" }
            require(signature.size in 1..MAX_KEY_BYTES) { "signature size ${signature.size} out of range" }
        }

        override fun encode(): ByteArray {
            val writer = ByteWriter(1 + 8 + publicKey.size + signature.size)
            writer.writeByte(kind.wireValue)
            writer.writeByteArray(publicKey, MAX_KEY_BYTES)
            writer.writeByteArray(signature, MAX_KEY_BYTES)
            WireExtensions.writeTrailing(writer, emptyList(), unknownExtensions)
            return writer.toByteArray()
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other == null || this::class != other::class) return false
            other as SetSignedPreKey
            return publicKey.contentEquals(other.publicKey) &&
                    signature.contentEquals(other.signature) &&
                    unknownExtensions == other.unknownExtensions
        }

        override fun hashCode(): Int =
            31 * (31 * publicKey.contentHashCode() + signature.contentHashCode()) + unknownExtensions.hashCode()

        companion object {
            /** Generous cap for a DER-encoded public key or a detached signature. */
            const val MAX_KEY_BYTES: Int = 256

            fun decode(bytes: ByteArray): SetSignedPreKey {
                val reader = ByteReader(bytes)
                require(reader.readByte() == GlobalEventKind.SET_SIGNED_PRE_KEY.wireValue) {
                    "Expected SET_SIGNED_PRE_KEY event kind"
                }
                val publicKey = reader.readByteArray(MAX_KEY_BYTES)
                val signature = reader.readByteArray(MAX_KEY_BYTES)
                val unknownExtensions = WireExtensions.readTrailing(reader)
                reader.requireFullyRead()
                return SetSignedPreKey(publicKey, signature, unknownExtensions)
            }
        }
    }

    /**
     * Replaces the whole account metadata of the author: display name and free-text fields
     * ([entries]) and media references ([media]). The subject is always the node's `senderAccountId`
     * (no target field), so an account can only edit itself. The last applied event in canonical order
     * wins; a null value or ref is ill-formed here (it only removes a key in a diff). Fold rules:
     * docs/modules/spaces/spaces.md Module A.
     */
    data class UpdateAccountMetadata(
        val entries: List<MetadataEntry>,
        val media: List<MediaEntry>,
        /** Fields from a newer writer that this version does not know, kept so the event encodes back unchanged. */
        val unknownExtensions: List<WireExtension> = emptyList(),
    ) : GlobalEventPayload {
        val kind: GlobalEventKind = GlobalEventKind.UPDATE_ACCOUNT_METADATA

        override fun encode(): ByteArray {
            val writer = ByteWriter(64)
            writer.writeByte(kind.wireValue)
            writeEntries(writer, entries)
            writeMedia(writer, media)
            WireExtensions.writeTrailing(writer, emptyList(), unknownExtensions)
            return writer.toByteArray()
        }

        companion object {
            fun decode(bytes: ByteArray): UpdateAccountMetadata {
                val reader = ByteReader(bytes)
                require(reader.readByte() == GlobalEventKind.UPDATE_ACCOUNT_METADATA.wireValue) {
                    "Expected UPDATE_ACCOUNT_METADATA event kind"
                }
                val entries = readEntries(reader)
                val media = readMedia(reader)
                val unknownExtensions = WireExtensions.readTrailing(reader)
                reader.requireFullyRead()
                return UpdateAccountMetadata(entries, media, unknownExtensions)
            }
        }
    }

    /**
     * Replaces the author device's whole list of offered [DeviceService]s (docs/modules/headless/plan.md §9);
     * an empty list withdraws everything. The author IS the subject, as for [SetSignedPreKey]: valid iff
     * the author device is ACTIVE and unsealed at that fold position, and the last valid one in canonical
     * order is the device's list. Removing or banning the device clears it.
     */
    data class SetDeviceServices(
        val services: List<DeviceService>,
        /** Fields from a newer writer that this version does not know, kept so the event encodes back unchanged. */
        val unknownExtensions: List<WireExtension> = emptyList(),
    ) : GlobalEventPayload {
        val kind: GlobalEventKind = GlobalEventKind.SET_DEVICE_SERVICES

        init {
            require(services.size <= DeviceService.MAX_SERVICES) { "at most ${DeviceService.MAX_SERVICES} services" }
            // A device holds one service per kind (device_services is keyed by it), so a list naming a kind twice is malformed.
            require(services.distinctBy { it.kindWire }.size == services.size) { "a device service kind appears twice" }
        }

        override fun encode(): ByteArray {
            val writer = ByteWriter(64)
            writer.writeByte(kind.wireValue)
            DeviceService.writeList(writer, services)
            WireExtensions.writeTrailing(writer, emptyList(), unknownExtensions)
            return writer.toByteArray()
        }

        companion object {
            fun decode(bytes: ByteArray): SetDeviceServices {
                val reader = ByteReader(bytes)
                require(reader.readByte() == GlobalEventKind.SET_DEVICE_SERVICES.wireValue) {
                    "Expected SET_DEVICE_SERVICES event kind"
                }
                val services = DeviceService.readList(reader)
                val unknownExtensions = WireExtensions.readTrailing(reader)
                reader.requireFullyRead()
                return SetDeviceServices(services, unknownExtensions)
            }
        }
    }

    /**
     * Names the network's policy file (docs/modules/updates.md §2.2): the https url every device fetches its network settings
     * from, unless its user set one; an empty [url] returns the network to the upstream default. Valid iff its author
     * is an effective admin, unsealed, at its fold position; the last valid one in canonical order is the network's.
     * A [url] that is not https stays VERIFIED with no effect (authenticity-only doctrine).
     */
    data class SetNetworkPolicySource(
        val url: String,
        /** Fields from a newer writer that this version does not know, kept so the event encodes back unchanged. */
        val unknownExtensions: List<WireExtension> = emptyList(),
    ) : GlobalEventPayload {
        val kind: GlobalEventKind = GlobalEventKind.SET_NETWORK_POLICY_SOURCE

        init {
            require(url.encodeToByteArray().size <= MAX_URL_BYTES) { "the policy url is over $MAX_URL_BYTES bytes" }
        }

        override fun encode(): ByteArray {
            val writer = ByteWriter(16 + url.length)
            writer.writeByte(kind.wireValue)
            writer.writeString(url)
            WireExtensions.writeTrailing(writer, emptyList(), unknownExtensions)
            return writer.toByteArray()
        }

        companion object {
            /** The longest url, a decode bound (the same as a device service's url). */
            const val MAX_URL_BYTES: Int = 256

            fun decode(bytes: ByteArray): SetNetworkPolicySource {
                val reader = ByteReader(bytes)
                require(reader.readByte() == GlobalEventKind.SET_NETWORK_POLICY_SOURCE.wireValue) {
                    "Expected SET_NETWORK_POLICY_SOURCE event kind"
                }
                val url = reader.readBoundedString(MAX_URL_BYTES)
                val unknownExtensions = WireExtensions.readTrailing(reader)
                reader.requireFullyRead()
                return SetNetworkPolicySource(url, unknownExtensions)
            }
        }
    }

    /**
     * Publishes the author device's push target, or clears it when [target] is null. The author IS the subject —
     * no target field. Separate from [SetDeviceServices]: a push target is something the device uses, not
     * something it offers.
     */
    data class SetPushTarget(
        val target: PushTarget?,
        /** Fields from a newer writer that this version does not know, kept so the event encodes back unchanged. */
        val unknownExtensions: List<WireExtension> = emptyList(),
    ) : GlobalEventPayload {
        val kind: GlobalEventKind = GlobalEventKind.SET_PUSH_TARGET

        override fun encode(): ByteArray {
            val writer = ByteWriter(64)
            writer.writeByte(kind.wireValue)
            writer.writeNullable(target) { PushTarget.write(writer, it) }
            WireExtensions.writeTrailing(writer, emptyList(), unknownExtensions)
            return writer.toByteArray()
        }

        companion object {
            fun decode(bytes: ByteArray): SetPushTarget {
                val reader = ByteReader(bytes)
                require(reader.readByte() == GlobalEventKind.SET_PUSH_TARGET.wireValue) {
                    "Expected SET_PUSH_TARGET event kind"
                }
                val target = reader.readNullable { PushTarget.read(reader) }
                val unknownExtensions = WireExtensions.readTrailing(reader)
                reader.requireFullyRead()
                return SetPushTarget(target, unknownExtensions)
            }
        }
    }

    /**
     * An event of a kind this version does not know, produced only by [decode]; this device never
     * builds one. Its node is never folded: it gets the `UNSUPPORTED` verdict, and is judged again
     * after an upgrade. The bytes are kept so the event encodes back unchanged.
     */
    class Unknown(val kindWire: Byte, bytes: ByteArray) : GlobalEventPayload {
        private val bytes: ByteArray = bytes.copyOf()

        override fun encode(): ByteArray = bytes.copyOf()

        override fun equals(other: Any?): Boolean =
            other is Unknown && kindWire == other.kindWire && bytes.contentEquals(other.bytes)

        override fun hashCode(): Int = 31 * kindWire + bytes.contentHashCode()

        override fun toString(): String = "Unknown(kindWire=$kindWire, ${bytes.size} bytes)"
    }

    companion object {
        fun decode(bytes: ByteArray): GlobalEventPayload {
            val first = ByteReader(bytes).readByte()
            val kind = GlobalEventKind.fromWireValue(first) ?: return Unknown(first, bytes)
            return when (kind) {
                GlobalEventKind.ADD_ACCOUNT -> AddAccount.decode(bytes)
                GlobalEventKind.ADD_DEVICE -> AddDevice.decode(bytes)
                GlobalEventKind.GRANT_ADMIN -> GrantAdmin.decode(bytes)
                GlobalEventKind.REMOVE_ADMIN -> RemoveAdmin.decode(bytes)
                GlobalEventKind.REMOVE_ACCOUNT -> RemoveAccount.decode(bytes)
                GlobalEventKind.REMOVE_DEVICE -> RemoveDevice.decode(bytes)
                GlobalEventKind.SET_SIGNED_PRE_KEY -> SetSignedPreKey.decode(bytes)
                GlobalEventKind.UPDATE_ACCOUNT_METADATA -> UpdateAccountMetadata.decode(bytes)
                GlobalEventKind.SET_DEVICE_SERVICES -> SetDeviceServices.decode(bytes)
                GlobalEventKind.SET_NETWORK_POLICY_SOURCE -> SetNetworkPolicySource.decode(bytes)
                GlobalEventKind.SET_PUSH_TARGET -> SetPushTarget.decode(bytes)
            }
        }
    }
}

internal enum class GlobalEventKind(val wireValue: Byte) {
    ADD_ACCOUNT(1),
    ADD_DEVICE(2),
    GRANT_ADMIN(3),
    REMOVE_ADMIN(4),
    REMOVE_ACCOUNT(5),
    REMOVE_DEVICE(6),
    SET_SIGNED_PRE_KEY(7),
    UPDATE_ACCOUNT_METADATA(8),

    /** 9 was used only on an unreleased branch; never reuse it. */
    SET_PUSH_TARGET(10),
    SET_DEVICE_SERVICES(11),
    SET_NETWORK_POLICY_SOURCE(12);

    companion object {
        /** The kind written as [value], or null for a kind this version does not know. */
        fun fromWireValue(value: Byte): GlobalEventKind? = entries.firstOrNull { it.wireValue == value }
    }
}

/**
 * Canonical account→device binding bytes — ONE form, THREE consumers: the newcomer's QR invite
 * ([Invite.accountKeySignature]), the recovering device's [RecoveryRequest.accountSignature], and
 * the fold's re-verification from [GlobalEventPayload.AddDevice] fields alone.
 *
 * Covers the full binding INCLUDING the onion endpoint: a signature omitting the endpoint would
 * let anyone capturing a plaintext recovery request relay the AddDevice with a substituted onion.
 * [DEVICE_BINDING_MAGIC] domain-separates the bytes so an account signature can never be replayed
 * as a different signed structure.
 *
 * Deliberately carries no key ids/versions — those are locally-minted DB bookkeeping, not
 * identity (§1: events carry only keys and bindings that cannot be derived).
 */
internal fun accountSignedDeviceBindingBytes(
    accountId: AccountId,
    deviceId: PeerId,
    signingPublicKey: ByteArray,
    encryptionPublicKey: ByteArray,
    torEndpoint: TorEndpoint,
    deviceType: DeviceType,
): ByteArray {
    val writer = ByteWriter(128 + torEndpoint.onionAddress.length)
    writer.writeBytes(DEVICE_BINDING_MAGIC)
    writer.writeString(accountId.id)
    writer.writePeerId(deviceId)
    writer.writeByteArray(signingPublicKey)
    writer.writeByteArray(encryptionPublicKey)
    writer.writeString(torEndpoint.onionAddress)
    writer.writeInt(torEndpoint.port)
    writer.writeByte(deviceType.wireValue)
    return writer.toByteArray()
}

private val DEVICE_BINDING_MAGIC =
    byteArrayOf('Y'.code.toByte(), 'S'.code.toByte(), 'D'.code.toByte(), 'B'.code.toByte(), '1'.code.toByte())
