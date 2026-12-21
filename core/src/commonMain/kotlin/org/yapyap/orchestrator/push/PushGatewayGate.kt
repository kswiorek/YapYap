package org.yapyap.orchestrator.push

import kotlinx.coroutines.flow.StateFlow
import org.yapyap.crypto.identity.LocalIdentity
import org.yapyap.orchestrator.OnboardingState
import org.yapyap.orchestrator.identity.IdentityReader
import org.yapyap.orchestrator.runtime.globalevent.GlobalEventRefusal
import org.yapyap.orchestrator.runtime.push.PushGatewayConfigRefusal

/**
 * The one answer to "may this device publish its next push change yet?": onboarding blocks every change during
 * setup, and an unconfirmed device cannot write to the chain at all. [DefaultPushService] maps the answer to its
 * public refusal vocabularies; [DefaultPushGatewaySetup] uses the confirmation check for the headless import path,
 * which never runs during onboarding.
 */
internal class PushGatewayGate(
    private val onboardingState: StateFlow<OnboardingState>?,
    private val identityReader: IdentityReader,
    private val localIdentity: LocalIdentity,
) {
    private fun onboarding(): Boolean = onboardingState?.value?.inProgress == true

    suspend fun isConfirmed(): Boolean = !identityReader.isDeviceProvisional(localIdentity.getLocalDeviceId())

    /** Why a target or gateway-disable change cannot be published now, or null when it can. */
    suspend fun publishRefusal(): GlobalEventRefusal? = when {
        onboarding() -> GlobalEventRefusal.OnboardingActive
        !isConfirmed() -> GlobalEventRefusal.NotReady
        else -> null
    }

    /** Why a gateway configuration change cannot be published now, or null when it can. */
    suspend fun configRefusal(): PushGatewayConfigRefusal? =
        if (onboarding() || !isConfirmed()) PushGatewayConfigRefusal.NotOnboarded else null
}
