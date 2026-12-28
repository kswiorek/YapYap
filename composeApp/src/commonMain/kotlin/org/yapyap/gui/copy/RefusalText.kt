package org.yapyap.gui.copy

import androidx.compose.runtime.Composable
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource
import org.yapyap.orchestrator.runtime.account.ImageRefusal
import org.yapyap.orchestrator.runtime.account.ProfileUpdateRefusal
import org.yapyap.orchestrator.runtime.friend.FriendRefusal
import org.yapyap.orchestrator.runtime.globalevent.GlobalEventRefusal
import org.yapyap.orchestrator.runtime.hosting.HostingRefusal
import org.yapyap.orchestrator.runtime.message.SendRefusal
import org.yapyap.orchestrator.runtime.onboarding.SponsorRefusal
import org.yapyap.orchestrator.runtime.push.AlertTargetRefusal
import org.yapyap.orchestrator.runtime.room.CreateRoomRefusal
import org.yapyap.orchestrator.runtime.room.RoomEventRefusal
import org.yapyap.orchestrator.runtime.settings.AccountSettingsRefusal
import org.yapyap.orchestrator.runtime.space.SpaceEventRefusal
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.refusal_alert_endpoint_not_reached
import yapyap.composeapp.generated.resources.refusal_alert_endpoint_refused
import yapyap.composeapp.generated.resources.refusal_alert_invalid_endpoint
import yapyap.composeapp.generated.resources.refusal_create_room_empty_members
import yapyap.composeapp.generated.resources.refusal_create_room_unknown_member
import yapyap.composeapp.generated.resources.refusal_direct_room
import yapyap.composeapp.generated.resources.refusal_friend_local
import yapyap.composeapp.generated.resources.refusal_friend_not_applicable
import yapyap.composeapp.generated.resources.refusal_friend_removed
import yapyap.composeapp.generated.resources.refusal_friend_unknown
import yapyap.composeapp.generated.resources.refusal_global_invalid_policy_url
import yapyap.composeapp.generated.resources.refusal_global_not_own_device
import yapyap.composeapp.generated.resources.refusal_global_onboarding_active
import yapyap.composeapp.generated.resources.refusal_global_recovery_key_required
import yapyap.composeapp.generated.resources.refusal_global_self_service_required
import yapyap.composeapp.generated.resources.refusal_global_target_not_eligible
import yapyap.composeapp.generated.resources.refusal_global_target_not_found
import yapyap.composeapp.generated.resources.refusal_hosting_access_denied
import yapyap.composeapp.generated.resources.refusal_hosting_access_not_checked
import yapyap.composeapp.generated.resources.refusal_hosting_file_unreadable
import yapyap.composeapp.generated.resources.refusal_hosting_invalid_ice_server
import yapyap.composeapp.generated.resources.refusal_hosting_invalid_key
import yapyap.composeapp.generated.resources.refusal_invalid_successor
import yapyap.composeapp.generated.resources.refusal_not_admin
import yapyap.composeapp.generated.resources.refusal_not_ready
import yapyap.composeapp.generated.resources.refusal_owner_irrevocable
import yapyap.composeapp.generated.resources.refusal_profile_fields_over_budget
import yapyap.composeapp.generated.resources.refusal_profile_image_too_large
import yapyap.composeapp.generated.resources.refusal_profile_image_unreadable
import yapyap.composeapp.generated.resources.refusal_profile_invalid_field_key
import yapyap.composeapp.generated.resources.refusal_profile_invalid_name
import yapyap.composeapp.generated.resources.refusal_profile_no_space
import yapyap.composeapp.generated.resources.refusal_role_not_found
import yapyap.composeapp.generated.resources.refusal_room_not_found
import yapyap.composeapp.generated.resources.refusal_room_not_member
import yapyap.composeapp.generated.resources.refusal_send_failed
import yapyap.composeapp.generated.resources.refusal_send_file_unreadable
import yapyap.composeapp.generated.resources.refusal_send_history_incomplete
import yapyap.composeapp.generated.resources.refusal_send_no_space
import yapyap.composeapp.generated.resources.refusal_send_not_member
import yapyap.composeapp.generated.resources.refusal_send_not_permitted
import yapyap.composeapp.generated.resources.refusal_send_too_large
import yapyap.composeapp.generated.resources.refusal_space_banned
import yapyap.composeapp.generated.resources.refusal_space_closed
import yapyap.composeapp.generated.resources.refusal_space_image_too_large
import yapyap.composeapp.generated.resources.refusal_space_image_unreadable
import yapyap.composeapp.generated.resources.refusal_space_invalid_metadata
import yapyap.composeapp.generated.resources.refusal_space_invalid_name
import yapyap.composeapp.generated.resources.refusal_space_invalid_room_type
import yapyap.composeapp.generated.resources.refusal_space_not_found
import yapyap.composeapp.generated.resources.refusal_space_not_member
import yapyap.composeapp.generated.resources.refusal_space_not_owner
import yapyap.composeapp.generated.resources.refusal_space_offer_not_found
import yapyap.composeapp.generated.resources.refusal_self_room
import yapyap.composeapp.generated.resources.refusal_space_room
import yapyap.composeapp.generated.resources.refusal_sponsor_malformed_invite
import yapyap.composeapp.generated.resources.refusal_sponsor_not_admin
import yapyap.composeapp.generated.resources.refusal_unknown_member

/** Whose picture an [ImageRefusal] is about: the copy names it. */
private enum class ImageSubject { PROFILE_PICTURE, SPACE_PICTURE }

/**
 * Single refusal→copy mapper. The backend returns typed values, never copy
 * (docs/modules/gui/06-yapyap-mapping.md §7); the copy lives in string resources. The functions suspend
 * for use in coroutines; [sendText], [globalText] and [hostingText] are the composable twins for views that render
 * a refusal.
 */
object RefusalText {
    suspend fun send(r: SendRefusal, overBy: Long = 0): String = getString(sendResource(r), overBy)

    @Composable
    fun sendText(r: SendRefusal, overBy: Long = 0): String = stringResource(sendResource(r), overBy)

    suspend fun createRoom(r: CreateRoomRefusal): String = getString(
        when (r) {
            CreateRoomRefusal.EMPTY_MEMBERS -> Res.string.refusal_create_room_empty_members
            CreateRoomRefusal.UNKNOWN_MEMBER -> Res.string.refusal_create_room_unknown_member
            CreateRoomRefusal.NOT_READY -> Res.string.refusal_not_ready
        },
    )

    suspend fun roomEvent(r: RoomEventRefusal): String = getString(
        when (r) {
            RoomEventRefusal.RoomNotFound -> Res.string.refusal_room_not_found
            RoomEventRefusal.NotAdmin -> Res.string.refusal_not_admin
            RoomEventRefusal.NotMember -> Res.string.refusal_room_not_member
            RoomEventRefusal.UnknownMember -> Res.string.refusal_unknown_member
            RoomEventRefusal.InvalidSuccessor -> Res.string.refusal_invalid_successor
            RoomEventRefusal.OwnerIrrevocable -> Res.string.refusal_owner_irrevocable
            RoomEventRefusal.SpaceRoom -> Res.string.refusal_space_room
            RoomEventRefusal.DirectRoom -> Res.string.refusal_direct_room
            RoomEventRefusal.SelfRoom -> Res.string.refusal_self_room
            RoomEventRefusal.NotReady -> Res.string.refusal_not_ready
        },
    )

    suspend fun accountSettings(r: AccountSettingsRefusal): String = getString(
        when (r) {
            AccountSettingsRefusal.NOT_READY -> Res.string.refusal_not_ready
        },
    )

    suspend fun friend(r: FriendRefusal): String = getString(
        when (r) {
            FriendRefusal.LOCAL_ACCOUNT -> Res.string.refusal_friend_local
            FriendRefusal.UNKNOWN_ACCOUNT -> Res.string.refusal_friend_unknown
            FriendRefusal.REMOVED_ACCOUNT -> Res.string.refusal_friend_removed
            FriendRefusal.NOT_APPLICABLE -> Res.string.refusal_friend_not_applicable
            FriendRefusal.NOT_READY -> Res.string.refusal_not_ready
        },
    )

    suspend fun space(r: SpaceEventRefusal): String = getString(
        when (r) {
            SpaceEventRefusal.SpaceNotFound -> Res.string.refusal_space_not_found
            SpaceEventRefusal.RoomNotFound -> Res.string.refusal_room_not_found
            SpaceEventRefusal.RoleNotFound -> Res.string.refusal_role_not_found
            SpaceEventRefusal.NotMember -> Res.string.refusal_space_not_member
            SpaceEventRefusal.Banned -> Res.string.refusal_space_banned
            SpaceEventRefusal.NotAdmin -> Res.string.refusal_not_admin
            SpaceEventRefusal.NotOwner -> Res.string.refusal_space_not_owner
            SpaceEventRefusal.UnknownAccount -> Res.string.refusal_unknown_member
            SpaceEventRefusal.TargetNotEligible -> Res.string.refusal_global_target_not_eligible
            SpaceEventRefusal.OwnerIrrevocable -> Res.string.refusal_owner_irrevocable
            SpaceEventRefusal.InvalidSuccessor -> Res.string.refusal_invalid_successor
            SpaceEventRefusal.InvalidName -> Res.string.refusal_space_invalid_name
            SpaceEventRefusal.InvalidMetadata -> Res.string.refusal_space_invalid_metadata
            SpaceEventRefusal.InvalidRoomType -> Res.string.refusal_space_invalid_room_type
            SpaceEventRefusal.SpaceClosed -> Res.string.refusal_space_closed
            SpaceEventRefusal.OfferNotFound -> Res.string.refusal_space_offer_not_found
            is SpaceEventRefusal.Image -> imageResource(r.reason, ImageSubject.SPACE_PICTURE)
            SpaceEventRefusal.HistoryIncomplete -> Res.string.refusal_not_ready
        },
    )

    suspend fun global(r: GlobalEventRefusal): String = getString(globalResource(r))

    /** [global]'s composable twin, for a refusal shown as state. */
    @Composable
    fun globalText(r: GlobalEventRefusal): String = stringResource(globalResource(r))

    /** For the form that registers an address another app alerts at. */
    @Composable
    fun alertTargetText(r: AlertTargetRefusal): String = when (r) {
        AlertTargetRefusal.InvalidEndpoint -> stringResource(Res.string.refusal_alert_invalid_endpoint)
        AlertTargetRefusal.EndpointRefused -> stringResource(Res.string.refusal_alert_endpoint_refused)
        AlertTargetRefusal.EndpointNotReached -> stringResource(Res.string.refusal_alert_endpoint_not_reached)
        is AlertTargetRefusal.NotPublished -> globalText(r.reason)
    }

    suspend fun hosting(r: HostingRefusal): String = getString(hostingResource(r))

    /** [hosting]'s composable twin, for the services pane. */
    @Composable
    fun hostingText(r: HostingRefusal): String = stringResource(hostingResource(r))

    suspend fun profile(r: ProfileUpdateRefusal): String = getString(profileResource(r))

    suspend fun sponsor(r: SponsorRefusal): String = getString(
        when (r) {
            SponsorRefusal.SponsorNotAdmin -> Res.string.refusal_sponsor_not_admin
            SponsorRefusal.SponsorNotReady -> Res.string.refusal_not_ready
            is SponsorRefusal.MalformedInvite -> Res.string.refusal_sponsor_malformed_invite
        },
    )

    private fun globalResource(r: GlobalEventRefusal): StringResource = when (r) {
        GlobalEventRefusal.NotAdmin -> Res.string.refusal_not_admin
        GlobalEventRefusal.NotReady -> Res.string.refusal_not_ready
        GlobalEventRefusal.TargetNotFound -> Res.string.refusal_global_target_not_found
        GlobalEventRefusal.NotOwnDevice -> Res.string.refusal_global_not_own_device
        GlobalEventRefusal.OnboardingActive -> Res.string.refusal_global_onboarding_active
        GlobalEventRefusal.InvalidSuccessor -> Res.string.refusal_invalid_successor
        GlobalEventRefusal.OwnerIrrevocable -> Res.string.refusal_owner_irrevocable
        GlobalEventRefusal.RecoveryKeyRequired -> Res.string.refusal_global_recovery_key_required
        GlobalEventRefusal.TargetNotEligible -> Res.string.refusal_global_target_not_eligible
        GlobalEventRefusal.SelfServiceRequired -> Res.string.refusal_global_self_service_required
        GlobalEventRefusal.InvalidPolicyUrl -> Res.string.refusal_global_invalid_policy_url
    }

    private fun hostingResource(r: HostingRefusal): StringResource = when (r) {
        HostingRefusal.FileUnreadable -> Res.string.refusal_hosting_file_unreadable
        HostingRefusal.InvalidIceServer -> Res.string.refusal_hosting_invalid_ice_server
        HostingRefusal.InvalidServiceAccountJson -> Res.string.refusal_hosting_invalid_key
        HostingRefusal.AccessDenied -> Res.string.refusal_hosting_access_denied
        HostingRefusal.AccessNotChecked -> Res.string.refusal_hosting_access_not_checked
    }

    private fun profileResource(r: ProfileUpdateRefusal): StringResource = when (r) {
        ProfileUpdateRefusal.InvalidName -> Res.string.refusal_profile_invalid_name
        ProfileUpdateRefusal.InvalidFieldKey -> Res.string.refusal_profile_invalid_field_key
        ProfileUpdateRefusal.FieldsOverBudget -> Res.string.refusal_profile_fields_over_budget
        is ProfileUpdateRefusal.Image -> imageResource(r.reason, ImageSubject.PROFILE_PICTURE)
        ProfileUpdateRefusal.NotReady -> Res.string.refusal_not_ready
    }

    private fun imageResource(r: ImageRefusal, subject: ImageSubject): StringResource = when (r) {
        ImageRefusal.TooLarge -> when (subject) {
            ImageSubject.PROFILE_PICTURE -> Res.string.refusal_profile_image_too_large
            ImageSubject.SPACE_PICTURE -> Res.string.refusal_space_image_too_large
        }

        ImageRefusal.Unreadable -> when (subject) {
            ImageSubject.PROFILE_PICTURE -> Res.string.refusal_profile_image_unreadable
            ImageSubject.SPACE_PICTURE -> Res.string.refusal_space_image_unreadable
        }

        ImageRefusal.NoSpace -> Res.string.refusal_profile_no_space
    }

    private fun sendResource(r: SendRefusal): StringResource = when (r) {
        SendRefusal.NotMember -> Res.string.refusal_send_not_member
        SendRefusal.TooLarge -> Res.string.refusal_send_too_large
        SendRefusal.HistoryIncomplete -> Res.string.refusal_send_history_incomplete
        SendRefusal.FileUnreadable -> Res.string.refusal_send_file_unreadable
        SendRefusal.NoSpace -> Res.string.refusal_send_no_space
        SendRefusal.SendFailed -> Res.string.refusal_send_failed
        SendRefusal.NotPermitted -> Res.string.refusal_send_not_permitted
    }
}
