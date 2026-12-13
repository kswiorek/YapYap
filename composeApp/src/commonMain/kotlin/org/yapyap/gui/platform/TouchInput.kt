package org.yapyap.gui.platform

/**
 * Whether touch is this platform's input (Android, iOS): no hover and no right-click, so a long-press opens a
 * message's actions; a soft keyboard whose Enter adds a newline, so the composer has a send button; and no keyboard
 * shortcuts or push-to-talk key to offer.
 */
expect fun touchInput(): Boolean
