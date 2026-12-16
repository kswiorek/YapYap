package org.yapyap.gui.screens.shell

import org.yapyap.gui.prefs.RailSlot

/** What a rail icon is: a space or a folder, by the id the [org.yapyap.gui.prefs.SpaceRail] knows it by. */
sealed interface RailRef {
    data class Space(val key: String) : RailRef

    data class Folder(val id: String) : RailRef
}

/**
 * One rail icon's vertical extent. A space inside an expanded folder has the folder's id as [container]; the
 * expanded folder's column is itself an item (a [RailRef.Folder] with [children] spaces) around those spaces. A
 * collapsed folder is one item. All items of a resolution share one coordinate space.
 */
data class RailItemBounds(
    val ref: RailRef,
    val container: String?,
    val top: Float,
    val bottom: Float,
    val children: Int = 0,
) {
    val middle: Float get() = (top + bottom) / 2f
}

/** Where releasing the dragged icon would put it, with what the rail draws to show it. */
sealed interface RailDrop {
    /** A space lands at [slot]; an insertion line is drawn at [lineY]. */
    data class SpaceSlot(val slot: RailSlot, val lineY: Float) : RailDrop

    /** A space joins the end of the folder [folderId], which holds [size] spaces; the folder is highlighted. */
    data class IntoFolder(val folderId: String, val size: Int) : RailDrop

    /** A space stacks onto the space [target]; the target is highlighted. */
    data class Stack(val target: String) : RailDrop

    /** A folder lands before top-level position [index]; an insertion line is drawn at [lineY]. */
    data class FolderSlot(val index: Int, val lineY: Float) : RailDrop
}

/** The share of an icon's height, centred, that stacks the dragged space onto it instead of inserting beside it. */
private const val STACK_ZONE = 0.5f

/**
 * Resolves the drop of [dragged] with the pointer at [pointerY] over [items]; null when the drop would change nothing
 * visible (the pointer is over the dragged icon itself, or there is nothing to drop among).
 */
fun resolveRailDrop(dragged: RailRef, pointerY: Float, items: List<RailItemBounds>): RailDrop? {
    val topLevel = items.filter { it.container == null }.sortedBy { it.top }
    if (topLevel.isEmpty()) return null
    return when (dragged) {
        is RailRef.Folder -> folderDrop(dragged, pointerY, topLevel)
        is RailRef.Space -> spaceDrop(dragged, pointerY, items, topLevel)
    }
}

private fun folderDrop(dragged: RailRef.Folder, pointerY: Float, topLevel: List<RailItemBounds>): RailDrop? {
    val hit = nearest(topLevel, pointerY)
    if (hit.ref == dragged) return null
    val index = topLevel.indexOf(hit) + if (pointerY < hit.middle) 0 else 1
    return RailDrop.FolderSlot(index, if (pointerY < hit.middle) hit.top else hit.bottom)
}

private fun spaceDrop(
    dragged: RailRef.Space,
    pointerY: Float,
    items: List<RailItemBounds>,
    topLevel: List<RailItemBounds>,
): RailDrop? {
    val openFolder = topLevel.firstOrNull { folder ->
        val ref = folder.ref
        ref is RailRef.Folder && pointerY in folder.top..folder.bottom && items.any { it.container == ref.id }
    }
    val openRef = openFolder?.ref
    if (openRef is RailRef.Folder) {
        val folderId = openRef.id
        val siblings = items.filter { it.container == folderId }.sortedBy { it.top }
        // A folder's header and gaps belong to the folder: there the pointer only picks a position among its spaces.
        return siblings.firstOrNull { pointerY in it.top..it.bottom }?.let { onIcon(dragged, pointerY, it, siblings) }
            ?: slotAmong(folderId, pointerY, siblings)
    }
    val hit = nearest(topLevel, pointerY)
    return onIcon(dragged, pointerY, hit, topLevel)
}

/** The drop with the pointer on [hit], one of [siblings]: the middle stacks, the rest inserts beside it. */
private fun onIcon(
    dragged: RailRef.Space,
    pointerY: Float,
    hit: RailItemBounds,
    siblings: List<RailItemBounds>
): RailDrop? {
    if (hit.ref == dragged) return null
    val inside = pointerY in hit.top..hit.bottom
    val margin = (hit.bottom - hit.top) * (1f - STACK_ZONE) / 2f
    val stacking = inside && pointerY in (hit.top + margin)..(hit.bottom - margin)
    if (stacking) {
        return when (val ref = hit.ref) {
            is RailRef.Space -> RailDrop.Stack(ref.key)
            is RailRef.Folder -> RailDrop.IntoFolder(ref.id, hit.children)
        }
    }
    val position = siblings.indexOf(hit) + if (pointerY < hit.middle) 0 else 1
    return RailDrop.SpaceSlot(RailSlot(hit.container, position), if (pointerY < hit.middle) hit.top else hit.bottom)
}

private fun slotAmong(folderId: String, pointerY: Float, siblings: List<RailItemBounds>): RailDrop {
    val position = siblings.count { it.middle < pointerY }
    val lineY = if (position == 0) siblings.first().top else siblings[position - 1].bottom
    return RailDrop.SpaceSlot(RailSlot(folderId, position), lineY)
}

private fun nearest(items: List<RailItemBounds>, y: Float): RailItemBounds =
    items.minBy { if (y < it.top) it.top - y else if (y > it.bottom) y - it.bottom else 0f }
