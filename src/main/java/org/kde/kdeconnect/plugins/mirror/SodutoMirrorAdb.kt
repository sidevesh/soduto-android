/*
 * SPDX-FileCopyrightText: 2026 Sannidhya Roy <sannidhya@thenoton.com>
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */

package org.kde.kdeconnect.plugins.mirror

import android.content.Context
import android.os.Build
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import org.bouncycastle.asn1.x500.X500NameBuilder
import org.bouncycastle.asn1.x500.style.BCStyle
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date

/**
 * The phone's own wireless debugging as the way to run scrcpy's server when Shizuku isn't there: Soduto
 * pairs with the phone's adb daemon once (the user types the six-digit code Android shows) and then
 * connects to it by itself whenever mirroring starts. Needs Android 11, the first with wireless debugging.
 */
internal object SodutoMirrorAdb {
    private const val PREFS_NAME = "soduto_mirror_adb"
    private const val KEY_PAIRED = "paired"

    private var instance: SodutoAdbManager? = null
    private var users = 0

    fun isSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    /** Soduto has paired with this phone's adb daemon (the daemon may have forgotten it since) */
    fun isPaired(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean(KEY_PAIRED, false)

    fun setPaired(context: Context, paired: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putBoolean(KEY_PAIRED, paired).apply()
    }

    /** A mirroring window starts using the connection: it stays up until the last one is done */
    @Synchronized
    fun acquire() {
        users++
    }

    /** A window is done; the last one disconnects from the adb daemon */
    @Synchronized
    fun release(context: Context) {
        users = maxOf(0, users - 1)
        if (users == 0) {
            try {
                instance?.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    @Synchronized
    fun manager(context: Context): AbsAdbConnectionManager {
        return instance ?: SodutoAdbManager(context.applicationContext).also { instance = it }
    }
}

/**
 * Our identity towards adbd: a key pair and a certificate around its public key, made once and kept in the
 * app's private files (adbd remembers the public key after pairing).
 */
private class SodutoAdbManager(context: Context) : AbsAdbConnectionManager() {
    private val key: PrivateKey
    private val cert: Certificate

    init {
        setApi(Build.VERSION.SDK_INT)
        val keyFile = File(context.filesDir, "soduto_adb_key.pk8")
        val certFile = File(context.filesDir, "soduto_adb_cert.der")
        var loadedKey: PrivateKey? = null
        var loadedCert: Certificate? = null
        if (keyFile.exists() && certFile.exists()) {
            try {
                loadedKey = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(keyFile.readBytes()))
                loadedCert = certFile.inputStream().use { CertificateFactory.getInstance("X.509").generateCertificate(it) }
            } catch (_: Exception) {
                loadedKey = null
                loadedCert = null
            }
        }
        if (loadedKey == null || loadedCert == null) {
            val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
            val name = X500NameBuilder(BCStyle.INSTANCE).addRDN(BCStyle.CN, "Soduto").build()
            val now = System.currentTimeMillis()
            val builder = JcaX509v3CertificateBuilder(
                name, BigInteger.valueOf(now), Date(now - 86_400_000L), Date(now + 10L * 365 * 86_400_000L), name, pair.public
            )
            val signer = JcaContentSignerBuilder("SHA256withRSA").build(pair.private)
            val encoded = builder.build(signer).encoded
            loadedKey = pair.private
            loadedCert = CertificateFactory.getInstance("X.509").generateCertificate(encoded.inputStream())
            keyFile.writeBytes(pair.private.encoded)
            certFile.writeBytes(encoded)
        }
        key = loadedKey
        cert = loadedCert
    }

    override fun getPrivateKey(): PrivateKey = key

    override fun getCertificate(): Certificate = cert

    override fun getDeviceName(): String = "Soduto"
}
