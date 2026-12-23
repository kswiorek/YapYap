package org.yapyap

import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readString
import kotlinx.io.writeString
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import org.yapyap.gui.session.runGuarded
import org.yapyap.protocol.Base64Url
import org.yapyap.protocol.envelopes.FcmClientConfig

/**
 * [PushRegistration] as `push-registration.json` in [dir], the app's no-backup files directory: outside the data
 * directory, which a reset wipes, and small enough to read in `Application.onCreate`. App-private, like the tokens
 * Firebase and the UnifiedPush connector keep in their own preferences. A file that doesn't parse reads as no
 * registration, which the next reconcile rebuilds.
 */
class PushRegistrationFile(private val dir: Path) : PushRegistrationStore {
    private val path = Path(dir, "push-registration.json")
    private val partial = Path(dir, "push-registration.json.tmp")

    override fun read(): PushRegistration = runGuarded {
        if (!SystemFileSystem.exists(path)) return@runGuarded PushRegistration()
        val raw = SystemFileSystem.source(path).buffered().use { it.readString() }
        json.decodeFromString(PushRegistration.serializer(), raw)
    }.getOrDefault(PushRegistration())

    /** Written whole and moved over the old file, so a crash mid-write leaves the old one. */
    override fun write(registration: PushRegistration) {
        SystemFileSystem.createDirectories(dir)
        val raw = json.encodeToString(PushRegistration.serializer(), registration)
        SystemFileSystem.sink(partial).buffered().use { it.writeString(raw) }
        SystemFileSystem.atomicMove(partial, path)
    }

    private companion object {
        // A failure this version doesn't know reads as none.
        val json = Json {
            ignoreUnknownKeys = true
            coerceInputValues = true
        }
    }
}

/** Bytes as base64url text. */
internal object Base64UrlSerializer : KSerializer<ByteArray> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("org.yapyap.Base64Url", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: ByteArray) = encoder.encodeString(Base64Url.padded.encode(value))
    override fun deserialize(decoder: Decoder): ByteArray = Base64Url.padded.decode(decoder.decodeString())
}

/** [FcmClientConfig] belongs to the core, whose protocol types know nothing of this library. */
internal object FcmClientConfigSerializer : KSerializer<FcmClientConfig> {
    @Serializable
    private class Fields(val projectId: String, val applicationId: String, val apiKey: String, val gcmSenderId: String)

    override val descriptor: SerialDescriptor = SerialDescriptor("org.yapyap.FcmClientConfig", Fields.serializer().descriptor)

    override fun serialize(encoder: Encoder, value: FcmClientConfig) = encoder.encodeSerializableValue(
        Fields.serializer(),
        Fields(value.projectId, value.applicationId, value.apiKey, value.gcmSenderId),
    )

    override fun deserialize(decoder: Decoder): FcmClientConfig =
        decoder.decodeSerializableValue(Fields.serializer())
            .let { FcmClientConfig(it.projectId, it.applicationId, it.apiKey, it.gcmSenderId) }
}
