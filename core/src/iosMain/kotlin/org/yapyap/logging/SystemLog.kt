@file:OptIn(BetaInteropApi::class)

package org.yapyap.logging

import kotlinx.cinterop.BetaInteropApi
import platform.Foundation.NSLog
import platform.Foundation.NSString
import platform.Foundation.create

/**
 * Writes [line] to the system log; the console of iOS's [FileAppLogger]. A Kotlin string goes to a variadic function as
 * a C string, which `%@` would take for an object and crash on.
 */
internal fun systemLog(line: String) = NSLog("%@", NSString.create(string = line))
