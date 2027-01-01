package org.yapyap.gui.files

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Regular
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.regular.Square
import compose.icons.fontawesomeicons.solid.CheckSquare
import compose.icons.fontawesomeicons.solid.FileAlt
import compose.icons.fontawesomeicons.solid.Film
import compose.icons.fontawesomeicons.solid.Times
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.LocalWidthClass
import org.yapyap.gui.components.WidthClass
import org.yapyap.gui.media.LocalYapImageLoader
import org.yapyap.gui.platform.touchInput
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.desc_tray_remove
import yapyap.composeapp.generated.resources.tray_keep_copy

private val TILE = 112.dp
private val REMOVE_MARK = 24.dp

/**
 * The files picked or dropped but not sent yet, above the composer: a picture shows itself, another file its name. One
 * row that scrolls on a Compact window, as many as needed on a wider one.
 */
@Composable
fun AttachTray(
    files: List<AttachedFile>,
    onKeepCopyChange: (key: String, keepCopy: Boolean) -> Unit,
    onRemove: (key: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val spacing = Arrangement.spacedBy(8.dp)
    val tiles = @Composable {
        files.forEach { attached ->
            AttachTile(
                attached,
                onKeepCopyChange = { onKeepCopyChange(attached.key, it) },
                onRemove = { onRemove(attached.key) },
            )
        }
    }
    if (LocalWidthClass.current == WidthClass.Compact) {
        Row(modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = spacing) { tiles() }
    } else {
        FlowRow(modifier, horizontalArrangement = spacing, verticalArrangement = spacing) { tiles() }
    }
}

@Composable
private fun AttachTile(
    attached: AttachedFile,
    onKeepCopyChange: (Boolean) -> Unit,
    onRemove: () -> Unit,
) {
    val colors = yapColors
    val type = attached.file.mimeType.orEmpty()
    var undrawable by remember(attached.key) { mutableStateOf(false) }
    Box(Modifier.size(TILE).clip(RoundedCornerShape(YapRadius.sm)).background(colors.bgRaised)) {
        if (type.startsWith("image/") && !undrawable) {
            AsyncImage(
                model = attached.file.source,
                contentDescription = attached.file.name,
                imageLoader = LocalYapImageLoader.current,
                contentScale = ContentScale.Crop,
                onError = { undrawable = true },
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            NamedFile(attached, isVideo = type.startsWith("video/"))
        }
        // A copy-only file is always sent as a copy: there is nothing to choose.
        if (!attached.file.copyOnly) {
            KeepCopy(attached.keepCopy, onKeepCopyChange, Modifier.align(Alignment.BottomStart))
        }
        Box(
            Modifier.align(Alignment.TopEnd).size(if (touchInput()) 48.dp else REMOVE_MARK + 8.dp)
                .clickable(role = Role.Button, interactionSource = null, indication = null, onClick = onRemove)
                .padding(4.dp),
            contentAlignment = Alignment.TopEnd,
        ) {
            Box(
                Modifier.size(REMOVE_MARK).clip(CircleShape).background(colors.bgApp),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    FontAwesomeIcons.Solid.Times,
                    stringResource(Res.string.desc_tray_remove, attached.file.name),
                    Modifier.size(12.dp),
                    colors.textStrong,
                )
            }
        }
    }
}

/** What stands for a file that cannot show itself: its kind, size and name. */
@Composable
private fun NamedFile(attached: AttachedFile, isVideo: Boolean) {
    val colors = yapColors
    Column(Modifier.fillMaxWidth().padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Icon(
            if (isVideo) FontAwesomeIcons.Solid.Film else FontAwesomeIcons.Solid.FileAlt,
            null,
            Modifier.size(20.dp),
            colors.iconDefault,
        )
        BasicText(
            attached.file.name,
            style = yapType.bodyXsMedium.copy(color = colors.textDefault),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        BasicText(
            formatBytes(attached.file.sizeBytes),
            style = yapType.bodyXs.copy(color = colors.textMuted),
            maxLines = 1,
        )
    }
}

/** The choice whether YapYap keeps a copy of the file, along the bottom of its tile. */
@Composable
private fun KeepCopy(checked: Boolean, onCheckedChange: (Boolean) -> Unit, modifier: Modifier = Modifier) {
    val colors = yapColors
    Box(
        modifier.fillMaxWidth().height(if (touchInput()) 48.dp else 24.dp).toggleable(
            checked,
            interactionSource = null,
            indication = null,
            role = Role.Checkbox,
            onValueChange = onCheckedChange,
        ),
        contentAlignment = Alignment.BottomStart,
    ) {
        Row(
            Modifier.fillMaxWidth().height(24.dp).background(colors.bgApp.copy(alpha = 0.85f)).padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                if (checked) FontAwesomeIcons.Solid.CheckSquare else FontAwesomeIcons.Regular.Square,
                null,
                Modifier.size(12.dp),
                colors.textStrong,
            )
            BasicText(
                stringResource(Res.string.tray_keep_copy),
                style = yapType.bodyXs.copy(color = colors.textStrong),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
