/*
 * SPDX-FileCopyrightText: 2026 Sannidhya Roy <sannidhya@thenoton.com>
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */

package org.kde.kdeconnect.plugins.clipboard

import android.content.ClipData
import android.content.IOnPrimaryClipChangedListener
import android.os.IBinder
import android.util.Log
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

/**
 * Talks to Android's clipboard service (hidden `IClipboard`) as the shell user, which, unlike a
 * normal app, is allowed to listen to and read the clipboard while in the background.
 * Only ever used inside Shizuku's process ([SodutoShizukuLogService]).
 *
 * `IClipboard` is not a public API and its method signatures gain parameters between Android
 * versions (attribution tag, user id, device id, ...). Arguments are therefore built from each
 * method's parameter types rather than hard-coded per version, and any failure is reported to the
 * caller, which falls back to watching the system log.
 */
internal class SodutoHiddenClipboard {
    private val clipboard: Any
    private val addListener: Method
    private val removeListener: Method
    private val getPrimaryClip: Method
    private var listener: IOnPrimaryClipChangedListener.Stub? = null

    init {
        try {
            HiddenApiBypass.addHiddenApiExemptions("L")
        } catch (t: Throwable) {
            // Not needed when the process isn't under hidden API enforcement
            Log.d(TAG, "Hidden API exemption not applied: $t")
        }
        val binder = Class.forName("android.os.ServiceManager")
            .getMethod("getService", String::class.java)
            .invoke(null, "clipboard") as IBinder?
            ?: throw IllegalStateException("No clipboard service")
        clipboard = Class.forName("android.content.IClipboard\$Stub")
            .getMethod("asInterface", IBinder::class.java)
            .invoke(null, binder)
            ?: throw IllegalStateException("Could not wrap the clipboard service")
        val type = Class.forName("android.content.IClipboard")
        addListener = type.methods.first { it.name == "addPrimaryClipChangedListener" }
        removeListener = type.methods.first { it.name == "removePrimaryClipChangedListener" }
        getPrimaryClip = type.methods.first { it.name == "getPrimaryClip" }
    }

    /** Starts calling [onClip] with the new clip after every change. Throws if unsupported. */
    fun start(onClip: (ClipData) -> Unit) {
        stop()
        val newListener = object : IOnPrimaryClipChangedListener.Stub() {
            override fun dispatchPrimaryClipChanged() {
                try {
                    (call(getPrimaryClip, null) as? ClipData)?.let(onClip)
                } catch (t: Throwable) {
                    Log.w(TAG, "Could not read the clipboard", t)
                }
            }
        }
        call(addListener, newListener)
        listener = newListener
    }

    fun stop() {
        val current = listener ?: return
        listener = null
        try {
            call(removeListener, current)
        } catch (t: Throwable) {
            Log.d(TAG, "Could not remove the clipboard listener: $t")
        }
    }

    private fun call(method: Method, listenerArg: Any?): Any? {
        try {
            return method.invoke(clipboard, *arguments(method, listenerArg))
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    }

    /**
     * Fills a call to `IClipboard`: the listener where the signature wants one, [SHELL_PACKAGE] as
     * the calling package, no attribution tag, user 0 and the default device (0) for the ints.
     */
    private fun arguments(method: Method, listenerArg: Any?): Array<Any?> {
        var strings = 0
        return method.parameterTypes.map { type ->
            when {
                type == String::class.java -> if (strings++ == 0) SHELL_PACKAGE else null
                type == Int::class.javaPrimitiveType -> 0
                type == Long::class.javaPrimitiveType -> 0L
                type == Boolean::class.javaPrimitiveType -> false
                listenerArg != null && type.isInstance(listenerArg) -> listenerArg
                else -> null
            }
        }.toTypedArray()
    }

    private companion object {
        const val TAG = "SodutoHiddenClipboard"
        const val SHELL_PACKAGE = "com.android.shell"
    }
}
