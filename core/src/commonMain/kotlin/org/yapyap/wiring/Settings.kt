package org.yapyap.wiring

import org.yapyap.protocol.envelopes.DeviceService

// ---------------------------------------------------------------------------
// The fields. This is the single place a setting is defined.
// ---------------------------------------------------------------------------

internal val FIELDS: List<Field> = listOf(
    ToggleField(
        id = "relayForOthers",
        title = "Relay for others",
        description = "Hold messages and files for other devices while they are offline. Phones start with it off, to save battery and mobile data.",
        group = "Router",
        source = FieldSource.USER,
        readValue = { it.router.relayForOthers },
        writeValue = { cfg, v -> cfg.copy(router = cfg.router.copy(relayForOthers = v)) },
    ),
    NumberField(
        id = "relayStoragePledgeBytes",
        title = "Relay storage",
        description = "Space this device lends to hold messages and files for other devices while they are offline.",
        group = "Router",
        source = FieldSource.USER,
        unit = "bytes",
        min = 1L,
        readValue = { it.router.relayStoragePledgeBytes },
        writeValue = { cfg, v -> cfg.copy(router = cfg.router.copy(relayStoragePledgeBytes = v)) },
    ),
    PeriodField(
        id = "ackLifetime",
        title = "ACK lifetime",
        description = "How long to wait for an acknowledgement before retrying.",
        group = "Router",
        source = FieldSource.USER,
        readValue = { it.router.ackLifetime },
        writeValue = { cfg, v -> cfg.copy(router = cfg.router.copy(ackLifetime = v)) },
    ),
    PeriodField(
        id = "gracePeriod",
        title = "Sync grace period",
        description = "Delay before an out-of-order message is considered missing.",
        group = "Sync",
        source = FieldSource.USER,
        readValue = { it.orchestrator.syncGracePeriod },
        writeValue = { cfg, v -> cfg.copy(orchestrator = cfg.orchestrator.copy(syncGracePeriod = v)) },
    ),
    PeriodField(
        id = "messageLifetime",
        title = "Message lifetime",
        description = "How long messages are retained. Controlled by the network.",
        group = "Router",
        source = FieldSource.NETWORK,

        readValue = { it.router.binaryEnvelopeLifetime },
        writeValue = { cfg, v -> cfg.copy(router = cfg.router.copy(binaryEnvelopeLifetime = v)) },
    ),
    PeriodField(
        id = "dedupRetention",
        title = "Dedup retention",
        description = "How long deduplication entries are retained. Controlled by the network.",
        group = "Router",
        source = FieldSource.NETWORK,
        readValue = { it.router.dedupRetention },
        writeValue = { cfg, v -> cfg.copy(router = cfg.router.copy(dedupRetention = v)) },
    ),
    NumberField(
        id = "smallFileMaxBytes",
        title = "Small file limit",
        description = "Files up to this size transfer directly; larger ones are pulled over WebRTC. Controlled by the network.",
        group = "Files",
        source = FieldSource.NETWORK,
        unit = "bytes",
        min = 1L,
        readValue = { it.router.smallFileMaxBytes },
        writeValue = { cfg, v -> cfg.copy(router = cfg.router.copy(smallFileMaxBytes = v)) },
    ),
    NumberField(
        id = "autoDownloadMaxBytes",
        title = "Automatic download limit",
        description = "Files up to this size download without asking.",
        group = "Files",
        source = FieldSource.USER,
        unit = "bytes",
        min = 0L,
        readValue = { it.orchestrator.autoDownloadMaxBytes },
        writeValue = { cfg, v -> cfg.copy(orchestrator = cfg.orchestrator.copy(autoDownloadMaxBytes = v)) },
    ),
    NumberField(
        id = "metadataBudgetBytes",
        title = "Profile text budget",
        description = "Text a profile may carry beyond its name; entries that do not fit are left out. Controlled by the network.",
        group = "Sync",
        source = FieldSource.NETWORK,
        unit = "bytes",
        min = 256L,
        max = Int.MAX_VALUE.toLong(),
        readValue = { it.orchestrator.metadataBudgetBytes.toLong() },
        writeValue = { cfg, v -> cfg.copy(orchestrator = cfg.orchestrator.copy(metadataBudgetBytes = v.toInt())) },
    ),
    PeriodField(
        id = "spaceOfferLifetime",
        title = "Space offer lifetime",
        description = "How long a received space invitation stays in the inbox. Controlled by the network.",
        group = "Sync",
        source = FieldSource.NETWORK,
        readValue = { it.orchestrator.spaceOfferLifetime },
        writeValue = { cfg, v -> cfg.copy(orchestrator = cfg.orchestrator.copy(spaceOfferLifetime = v)) },
    ),
    TextField(
        id = "iceServerUrls",
        title = "Offered ICE server",
        description = "A STUN or TURN server this device offers the network for calls and direct links, as stun:, turn: or turns: urls separated by spaces. Every member can read it.",
        group = "Services",
        source = FieldSource.USER,
        readValue = { it.orchestrator.iceServerUrls.joinToString(" ") },
        writeValue = { cfg, v ->
            val urls = v.split(' ', ',').filter { it.isNotBlank() }
            if (urls.isNotEmpty()) DeviceService.IceServer(urls, null, null) // refuses what the wire would refuse
            cfg.copy(orchestrator = cfg.orchestrator.copy(iceServerUrls = urls))
        },
    ),
    TextField(
        id = "iceServerUsername",
        title = "Offered ICE server username",
        description = "The username of the offered TURN server, if it needs one.",
        group = "Services",
        source = FieldSource.USER,
        readValue = { it.orchestrator.iceServerUsername },
        writeValue = { cfg, v -> cfg.copy(orchestrator = cfg.orchestrator.copy(iceServerUsername = v.trim())) },
    ),
    TextField(
        id = "iceServerCredential",
        title = "Offered ICE server credential",
        description = "The credential of the offered TURN server. Every member of the network can read it.",
        group = "Services",
        source = FieldSource.USER,
        isSecret = true,
        readValue = { it.orchestrator.iceServerCredential },
        writeValue = { cfg, v -> cfg.copy(orchestrator = cfg.orchestrator.copy(iceServerCredential = v.trim())) },
    ),
)
