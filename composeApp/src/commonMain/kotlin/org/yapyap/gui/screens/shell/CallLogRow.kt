package org.yapyap.gui.screens.shell

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Phone
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.message.CallLogSummary
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.protocol.AccountId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.call_log_duration_hours
import yapyap.composeapp.generated.resources.call_log_duration_minutes
import yapyap.composeapp.generated.resources.call_log_duration_seconds
import yapyap.composeapp.generated.resources.call_log_missed
import yapyap.composeapp.generated.resources.call_log_missed_no_duration
import yapyap.composeapp.generated.resources.call_log_started
import yapyap.composeapp.generated.resources.call_log_started_lasted
import yapyap.composeapp.generated.resources.time_am
import yapyap.composeapp.generated.resources.time_pm
import kotlin.time.Duration

/** How a call's length reads in a sentence: a few seconds, whole minutes, or whole hours. */
internal sealed interface CallDuration {
    data object FewSeconds : CallDuration
    data class Minutes(val count: Int) : CallDuration
    data class Hours(val count: Int) : CallDuration
}

/** Which sentence a call log line reads as, for the local account or a peer. */
internal sealed interface CallLogLine {
    /** "{name} started a call." — also used when the call is ongoing or its length is unknown. */
    data object Started : CallLogLine

    /** "{name} started a call that lasted {duration}." */
    data class StartedLasted(val duration: CallDuration) : CallLogLine

    /** "You missed a call from {name}[ that lasted {duration}]." */
    data class Missed(val duration: CallDuration?) : CallLogLine
}

/** Length in words: under a minute reads as a few seconds, from an hour on it counts hours (rounded down). */
internal fun callDuration(duration: Duration): CallDuration {
    val minutes = duration.inWholeMinutes
    return when {
        minutes < 1 -> CallDuration.FewSeconds
        minutes < 60 -> CallDuration.Minutes(minutes.toInt())
        else -> CallDuration.Hours((minutes / 60).toInt())
    }
}

/**
 * The sentence for a call log line. [own] is true when the local account wrote the line; a missed call
 * only reads as "missed" for the account that did not join it, so the author of the line never sees it.
 */
internal fun callLogLine(call: CallLogSummary?, own: Boolean): CallLogLine {
    if (call == null || call.ongoing) return CallLogLine.Started
    if (call.missed && !own) return CallLogLine.Missed(call.duration?.let(::callDuration))
    return call.duration?.let { CallLogLine.StartedLasted(callDuration(it)) } ?: CallLogLine.Started
}

/** Marks where the author's name goes in a call sentence, so the name alone can be drawn in the strong colour. */
private const val CALL_NAME_MARK = ""

/**
 * One call log line of the chat, like Discord's system messages: a phone icon, the sentence and the time
 * of the call. The icon is green for a call that went through and red for one the account missed.
 */
@Composable
internal fun CallLogRow(
    item: MessageDisplayItem.Call,
    authorName: String,
    localId: AccountId?,
    timestamps24h: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = yapColors
    val line = callLogLine(item.call, own = localId != null && item.accountId == localId)
    val sentence = callLogSentence(line)
    val text = remember(sentence, authorName, colors.textStrong, colors.textMuted) {
        buildAnnotatedString {
            val parts = sentence.split(CALL_NAME_MARK, limit = 2)
            append(parts[0])
            withStyle(SpanStyle(color = colors.textStrong)) { append(authorName) }
            if (parts.size > 1) append(parts[1])
        }
    }
    val am = stringResource(Res.string.time_am)
    val pm = stringResource(Res.string.time_pm)
    val time = remember(item.timestamp, timestamps24h, am, pm) { formatTime(item.timestamp, timestamps24h, am, pm) }
    val isMissed = line is CallLogLine.Missed
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Icon(
            FontAwesomeIcons.Solid.Phone,
            contentDescription = null,
            modifier = Modifier.size(16.dp),
            tint = if (isMissed) colors.danger else colors.positive,
        )
        Spacer(Modifier.width(8.dp))
        BasicText(text, style = yapType.bodyMd.copy(color = colors.textMuted), modifier = Modifier.padding(end = 8.dp))
        BasicText(time, style = yapType.bodyXs.copy(color = colors.textMuted), maxLines = 1)
    }
}

/** The localized sentence of [line], with [CALL_NAME_MARK] standing in for the author's name. */
@Composable
private fun callLogSentence(line: CallLogLine): String = when (line) {
    CallLogLine.Started -> stringResource(Res.string.call_log_started, CALL_NAME_MARK)
    is CallLogLine.StartedLasted ->
        stringResource(Res.string.call_log_started_lasted, CALL_NAME_MARK, callDurationText(line.duration))

    is CallLogLine.Missed -> line.duration?.let {
        stringResource(Res.string.call_log_missed, CALL_NAME_MARK, callDurationText(it))
    } ?: stringResource(Res.string.call_log_missed_no_duration, CALL_NAME_MARK)
}

@Composable
private fun callDurationText(duration: CallDuration): String = when (duration) {
    CallDuration.FewSeconds -> stringResource(Res.string.call_log_duration_seconds)
    is CallDuration.Minutes -> pluralStringResource(
        Res.plurals.call_log_duration_minutes, duration.count, duration.count,
    )

    is CallDuration.Hours -> pluralStringResource(Res.plurals.call_log_duration_hours, duration.count, duration.count)
}
