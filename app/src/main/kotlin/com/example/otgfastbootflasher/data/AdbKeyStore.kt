package com.example.otgfastbootflasher.data

import android.app.Application
import com.example.otgfastbootflasher.core.adb.RsaAdbKey
import java.io.File

/**
 * Keeps this tablet's ADB RSA identity in the app's private storage (no backup, not exported). The phone shows its own
 * "Allow USB debugging?" dialog for it; the user must approve on the phone.
 */
class AdbKeyStore(private val app: Application) {
    private val dir: File get() = File(app.filesDir, "adb").also { it.mkdirs() }

    fun loadOrCreate(): RsaAdbKey {
        val priv = File(dir, "adbkey.pk8")
        val pub = File(dir, "adbkey.x509")
        if (priv.exists() && pub.exists()) {
            try {
                return RsaAdbKey.fromEncoded(priv.readBytes(), pub.readBytes())
            } catch (_: Exception) {
                // damaged key files: fall through and make a new identity (the phone will ask again)
            }
        }
        val key = RsaAdbKey.generate()
        priv.writeBytes(key.encodedPrivate())
        pub.writeBytes(key.encodedPublic())
        return key
    }
}
