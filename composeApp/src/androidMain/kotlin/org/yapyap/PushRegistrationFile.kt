package org.yapyap

import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readString
import kotlinx.io.writeString
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.unifiedpush.android.connector.FailedReason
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
        json.decodeFromString(StoredRegistration.serializer(), raw).toRegistration()
    }.getOrDefault(PushRegistration())

    /** Written whole and moved over the old file, so a crash mid-write leaves the old one. */
    override fun write(registration: PushRegistration) {
        SystemFileSystem.createDirectories(dir)
        val raw = json.encodeToString(StoredRegistration.serializer(), StoredRegistration.of(registration))
        SystemFileSystem.sink(partial).buffered().use { it.writeString(raw) }
        SystemFileSystem.atomicMove(partial, path)
    }

    /**
     * The on-disk schema, deliberately separate from the runtime models: this file is app-private persistence, so
     * a model change does not change its shape. Conversion happens only in [toRegistration] and [of].
     */
    @Serializable
    private data class StoredRegistration(
        val fcm: StoredFcmConfig? = null,
        val unifiedPush: StoredUnifiedPush? = null,
        val declinedDistributor: String? = null,
    ) {
        fun toRegistration(): PushRegistration = PushRegistration(
            fcmConfig = fcm?.toConfig(),
            unifiedPush = unifiedPush?.toRegistration(),
            declinedDistributor = declinedDistributor,
        )

        companion object {
            fun of(registration: PushRegistration): StoredRegistration = StoredRegistration(
                fcm = registration.fcmConfig?.let(StoredFcmConfig::of),
                unifiedPush = registration.unifiedPush?.let(StoredUnifiedPush::of),
                declinedDistributor = registration.declinedDistributor,
            )
        }
    }

    @Serializable
    private data class StoredFcmConfig(
        val projectId: String,
        val applicationId: String,
        val apiKey: String,
        val gcmSenderId: String,
    ) {
        fun toConfig(): FcmClientConfig? = runCatching {
            FcmClientConfig(projectId, applicationId, apiKey, gcmSenderId)
        }.getOrNull()

        companion object {
            fun of(config: FcmClientConfig): StoredFcmConfig =
                StoredFcmConfig(config.projectId, config.applicationId, config.apiKey, config.gcmSenderId)
        }
    }

    @Serializable
    private data class StoredUnifiedPush(
        val distributor: String,
        val vapidPublicKey: String? = null,
        val endpoint: StoredEndpoint? = null,
        val failure: String? = null,
    ) {
        fun toRegistration(): UnifiedPushRegistration =
            UnifiedPushRegistration(
                distributor = distributor,
                vapidPublicKey = vapidPublicKey,
                endpoint = endpoint?.toEndpoint(),
                failure = failure?.let { name -> FailedReason.entries.firstOrNull { it.name == name } },
            )

        companion object {
            fun of(asked: UnifiedPushRegistration): StoredUnifiedPush =
                StoredUnifiedPush(
                    distributor = asked.distributor,
                    vapidPublicKey = asked.vapidPublicKey,
                    endpoint = asked.endpoint?.let(StoredEndpoint::of),
                    failure = asked.failure?.name,
                )
        }
    }

    /** Not a data class: the URL and the `auth` secret let anyone push to the device, so no `toString` prints them. */
    @Serializable
    private class StoredEndpoint(val url: String, val p256dh: String, val auth: String) {
        fun toEndpoint(): UnifiedPushEndpoint =
            UnifiedPushEndpoint(url, Base64Url.padded.decode(p256dh), Base64Url.padded.decode(auth))

        companion object {
            fun of(endpoint: UnifiedPushEndpoint): StoredEndpoint =
                StoredEndpoint(
                    endpoint.url,
                    Base64Url.padded.encode(endpoint.p256dh),
                    Base64Url.padded.encode(endpoint.auth),
                )
        }
    }

    private companion object {
        val json = Json { ignoreUnknownKeys = true }
    }
}
