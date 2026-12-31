package org.yapyap.gui.session

import org.yapyap.gui.platform.LocalFile

/**
 * What another app shared into this one (the phone's share sheet), waiting for the user to pick a room: [files] go to
 * that room's attach tray, [text] (a link, a note) into its composer. One of them is there.
 */
data class IncomingShare(val files: List<LocalFile>, val text: String?)
