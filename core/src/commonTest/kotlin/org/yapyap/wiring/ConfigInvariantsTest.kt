package org.yapyap.wiring

import org.yapyap.config.ConfigValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class ConfigInvariantsTest {

    private val defaults = RuntimeConfig()

    private fun assertBreaksOne(config: RuntimeConfig, mentioning: String) {
        val violations = ConfigInvariants.violations(config)
        assertEquals(1, violations.size, "expected one violation, got $violations")
        assertTrue(mentioning in violations.single(), "expected '$mentioning' in ${violations.single()}")
    }

    @Test
    fun defaults_holdEveryRelation() {
        assertEquals(emptyList(), ConfigInvariants.violations(defaults))
    }

    @Test
    fun signalLifetime_longerThanSupersededSessionsAreKept_isReported() {
        val config = defaults.copy(
            router = defaults.router.copy(signalLifetime = defaults.crypto.supersededSessionRetention),
        )

        assertBreaksOne(config, "Link signal lifetime")
    }

    @Test
    fun callPushWakeWindow_longerThanTheRingWindow_isReported() {
        val config = defaults.copy(
            router = defaults.router.copy(pushWakeCallWindow = defaults.orchestrator.callRingWindow + 1.seconds),
        )
        assertBreaksOne(config, "Call push wake window")
    }

    @Test
    fun ownDeviceDeclines_keptForLessThanTheRingWindow_areReported() {
        val config = defaults.copy(
            router = defaults.router.copy(ownDeviceDeclinesKept = defaults.orchestrator.callRingWindow - 1.seconds),
        )
        assertBreaksOne(config, "Declines of a device that left")
    }

    @Test
    fun callPushWakeWindow_equalToTheRingWindow_holds() {
        val config = defaults.copy(
            router = defaults.router.copy(pushWakeCallWindow = defaults.orchestrator.callRingWindow),
        )
        assertEquals(emptyList(), ConfigInvariants.violations(config))
    }

    @Test
    fun transferTtl_mustBeShorterThanSupersededSessionRetention() {
        val config =
            defaults.copy(crypto = defaults.crypto.copy(supersededSessionRetention = defaults.router.fileTransferTtl))
        val violations = ConfigInvariants.violations(config)
        assertEquals(2, violations.size, "expected two violations, got $violations")
        assertTrue(violations.any { "File transfer TTL" in it }, "expected file TTL violation in $violations")
        assertTrue(violations.any { "Envelope lifetime" in it }, "expected envelope lifetime violation in $violations")
    }

    private fun retiredPreKeyViolations(config: RuntimeConfig): List<String> =
        ConfigInvariants.violations(config).filter { "retired signed prekey" in it }

    @Test
    fun retiredSignedPreKeyRetention_atOrBelowEnvelopeLifetimeAndFileTtl_isReportedForBoth() {
        val config = defaults.copy(
            crypto = defaults.crypto.copy(retiredSignedPreKeyRetention = defaults.router.binaryEnvelopeLifetime),
        )
        val violations = retiredPreKeyViolations(config)
        assertEquals(2, violations.size, "expected two violations, got $violations")
        assertTrue(violations.any { "Envelope lifetime" in it }, "expected envelope violation in $violations")
        assertTrue(violations.any { "File transfer TTL" in it }, "expected file TTL violation in $violations")
    }

    @Test
    fun retiredSignedPreKeyRetention_belowEnvelopeLifetime_isReported() {
        val config = defaults.copy(
            router = defaults.router.copy(binaryEnvelopeLifetime = 7.days),
        )
        val violations = retiredPreKeyViolations(config)
        assertEquals(1, violations.size, "expected one violation, got $violations")
        assertTrue("Envelope lifetime" in violations.single())
    }

    @Test
    fun retiredSignedPreKeyRetention_belowFileTransferTtl_isReported() {
        val config = defaults.copy(
            router = defaults.router.copy(fileTransferTtl = 7.days),
        )
        val violations = retiredPreKeyViolations(config)
        assertEquals(1, violations.size, "expected one violation, got $violations")
        assertTrue("File transfer TTL" in violations.single())
    }

    @Test
    fun retiredSignedPreKeyRetention_aboveBothLifetimes_isAccepted() {
        val config = defaults.copy(
            crypto = defaults.crypto.copy(retiredSignedPreKeyRetention = 4.days),
        )
        assertEquals(emptyList(), retiredPreKeyViolations(config))
    }

    @Test
    fun staging_mustHoldThePushWindow() = assertBreaksOne(
        defaults.copy(router = defaults.router.copy(maxInFlightChunks = 1_000)),
        "push window",
    )

    @Test
    fun largeFileStreamWindow_mustExceedACheckpoint() = assertBreaksOne(
        defaults.copy(router = defaults.router.copy(largeFileStreamWindowBytes = defaults.orchestrator.fileCheckpointBytes)),
        "Large-file stream window",
    )

    @Test
    fun stallTimeout_mustExceedTheChunkAckTimeout() = assertBreaksOne(
        defaults.copy(orchestrator = defaults.orchestrator.copy(fileStallTimeout = 30.seconds)),
        "chunk ACK timeout",
    )

    @Test
    fun onboardingSession_mustOutliveTheBootstrapIntro() = assertBreaksOne(
        defaults.copy(orchestrator = defaults.orchestrator.copy(onboardingSessionLifetime = 5.minutes)),
        "bootstrap intro lifetime",
    )

    @Test
    fun answerTimeout_mustBeShorterThanTheSessionAwaitTimeout() = assertBreaksOne(
        defaults.copy(webRtc = defaults.webRtc.copy(answerTimeout = defaults.router.sessionAwaitTimeout)),
        "WebRTC answer timeout",
    )

    @Test
    fun sweepInterval_mustBeLongerThanThePingInterval() = assertBreaksOne(
        defaults.copy(router = defaults.router.copy(sweepInterval = defaults.router.pingInterval)),
        "Availability sweep",
    )

    // Two test-only fields on either side of the first relation; the registry has none.
    private val ttl = PeriodField(
        id = "ttl", title = "", description = "", group = "Test", source = FieldSource.USER,
        readValue = { it.router.fileTransferTtl },
        writeValue = { cfg, v -> cfg.copy(router = cfg.router.copy(fileTransferTtl = v)) },
    )
    private val retention = PeriodField(
        id = "retention", title = "", description = "", group = "Test", source = FieldSource.USER,
        readValue = { it.crypto.supersededSessionRetention },
        writeValue = { cfg, v -> cfg.copy(crypto = cfg.crypto.copy(supersededSessionRetention = v)) },
    )
    private val fields = listOf(ttl, retention)

    @Test
    fun derive_landsRelatedOverridesWhateverTheirOrder() {
        // ttl comes first in the field list but only fits once retention has landed.
        val derivation = deriveChecked(
            mapOf(
                "ttl" to ConfigValue.Period(4.days),
                "retention" to ConfigValue.Period(5.days),
            ),
            defaults,
            fields,
        )
        assertEquals(emptyMap(), derivation.rejected)
        assertEquals(4.days, derivation.config.router.fileTransferTtl)
        assertEquals(5.days, derivation.config.crypto.supersededSessionRetention)
    }

    @Test
    fun derive_dropsAnOverrideThatBreaksARelation_atLoad() {
        val derivation = deriveChecked(mapOf("ttl" to ConfigValue.Period(4.days)), defaults, fields)
        assertTrue("ttl" in derivation.rejected, "rejected: ${derivation.rejected}")
        assertEquals(defaults, derivation.config)
    }

    @Test
    fun settingsChange_thatBreaksARelation_isRefused() {
        val current = mapOf<String, ConfigValue>("retention" to ConfigValue.Period(5.days))
        val shorter = mapOf("retention" to ConfigValue.Period(1.days))
        val longer = mapOf("retention" to ConfigValue.Period(4.days))
        assertNotNull(refusalOf("retention", current, shorter, defaults, fields))
        assertNull(refusalOf("retention", current, longer, defaults, fields))
    }

    @Test
    fun clearingASetting_thatAnotherNeeds_isRefused() {
        val current = mapOf<String, ConfigValue>(
            "ttl" to ConfigValue.Period(3.days),
            "retention" to ConfigValue.Period(5.days),
        )
        // Without the retention override, retention falls back to 3 days and ttl no longer fits.
        assertNotNull(refusalOf("retention", current, current - "retention", defaults, fields))
    }
}
