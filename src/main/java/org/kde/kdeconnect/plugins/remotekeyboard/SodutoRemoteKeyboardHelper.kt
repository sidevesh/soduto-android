/*
 * SPDX-FileCopyrightText: 2026 Sannidhya Roy <sannidhya@thenoton.com>
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */

package org.kde.kdeconnect.plugins.remotekeyboard

internal object SodutoRemoteKeyboardHelper {

    /**
     * Applies the Shift modifier to a single character.
     * Used when Soduto macOS sends the raw key + a separate shift flag (e.g. "c" + shift:true → "C",
     * "[" + shift:true → "{"). Covers US keyboard layout symbols; letters use standard uppercase.
     * Keys that are already shifted pass through unchanged ("C" stays "C").
     */
    fun applyShift(key: String): String {
        if (key.length != 1) return key
        val c = key[0]
        if (c.isLetter()) return key.uppercase()
        return when (c) {
            '`' -> "~"; '1' -> "!"; '2' -> "@"
            '3' -> "#"; '4' -> "$"; '5' -> "%"
            '6' -> "^"; '7' -> "&"; '8' -> "*"
            '9' -> "("; '0' -> ")"; '-' -> "_"
            '=' -> "+"; '[' -> "{"; ']' -> "}"
            '\\' -> "|"; ';' -> ":"; '\'' -> "\""
            ',' -> "<"; '.' -> ">"; '/' -> "?"
            else -> key
        }
    }
}
