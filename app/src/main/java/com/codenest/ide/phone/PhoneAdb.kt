package com.codenest.ide.phone

import android.content.Context
import android.os.Build
import android.system.Os
import android.util.Log
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/**
 * CodeNest's own ADB client identity (RSA key + self-signed certificate), kept
 * ONLY in the app's private storage (files/phone), never in the Linux home or
 * the phone's shared storage. Used to pair with wireless debugging once and to
 * connect to it for the few seconds it takes to start [ShellHelper].
 */
class PhoneAdb private constructor(
    private val key: PrivateKey,
    private val cert: Certificate,
) : AbsAdbConnectionManager() {

    init {
        setApi(Build.VERSION.SDK_INT)
        setTimeout(15, TimeUnit.SECONDS)
    }

    override fun getPrivateKey(): PrivateKey = key
    override fun getCertificate(): Certificate = cert
    // The name shown under "Paired devices" in Wireless debugging.
    override fun getDeviceName(): String = "CodeNest"

    companion object {
        private const val TAG = "CodeNest/PhoneAdb"

        fun dir(ctx: Context) = File(ctx.filesDir, "phone")

        /** Loads the identity, creating it on first use. */
        fun create(ctx: Context): PhoneAdb {
            resetTlsContext()
            val d = dir(ctx).apply { mkdirs() }
            runCatching { Os.chmod(d.absolutePath, 0b111_000_000) } // 0700
            val keyFile = File(d, "adbkey.pk8")
            val certFile = File(d, "adbkey.crt")
            if (keyFile.isFile && certFile.isFile) {
                try {
                    val key = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(keyFile.readBytes()))
                    val cert = CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(certFile.readBytes()))
                    Log.i(TAG, "✅ [create]: identity loaded")
                    return PhoneAdb(key, cert)
                } catch (e: Exception) {
                    Log.e(TAG, "🛑 [create]: stored identity unreadable, making a new one (pairing again needed)", e)
                }
            }
            Log.i(TAG, "⚙️ [create]: generating a new RSA-2048 identity")
            val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
            val der = selfSignedCert(kp.public.encoded, kp.private)
            writePrivate(keyFile, kp.private.encoded)
            writePrivate(certFile, der)
            val cert = CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(der))
            return PhoneAdb(kp.private, cert)
        }

        fun hasIdentity(ctx: Context) = File(dir(ctx), "adbkey.pk8").isFile && File(dir(ctx), "adbkey.crt").isFile

        /**
         * libadb builds its TLS context once per process, around the first key it sees, and
         * reuses it for ever. After "Forget pairing" the app paired with a NEW key but still
         * showed the OLD certificate when connecting, so Android refused every connection
         * (CERTIFICATE_VERIFY_FAILED) until the app's process restarted. Drop the cached
         * context so the next connection is built with the current key.
         */
        private fun resetTlsContext() {
            try {
                Class.forName("io.github.muntashirakon.adb.SslUtils").getDeclaredField("sslContext")
                    .apply { isAccessible = true }.set(null, null)
                Log.i(TAG, "📦 [resetTlsContext]: cached TLS context dropped")
            } catch (e: Exception) {
                Log.e(TAG, "🛑 [resetTlsContext]: cannot reset libadb's TLS context", e)
            }
        }

        fun forget(ctx: Context) {
            Log.w(TAG, "🛑 [forget]: deleting the ADB identity")
            File(dir(ctx), "adbkey.pk8").delete()
            File(dir(ctx), "adbkey.crt").delete()
        }

        private fun writePrivate(f: File, bytes: ByteArray) {
            val tmp = File(f.parentFile, ".${f.name}.tmp")
            tmp.writeBytes(bytes)
            runCatching { Os.chmod(tmp.absolutePath, 0b110_000_000) } // 0600
            if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
        }

        // ---- A minimal DER encoder for one self-signed X.509 v3 certificate ----
        // (adbd only looks at the public key; this avoids a crypto library.)

        private fun tlv(tag: Int, content: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(tag)
            val n = content.size
            when {
                n < 0x80 -> out.write(n)
                n < 0x100 -> { out.write(0x81); out.write(n) }
                n < 0x10000 -> { out.write(0x82); out.write(n ushr 8); out.write(n and 0xff) }
                else -> { out.write(0x83); out.write(n ushr 16); out.write((n ushr 8) and 0xff); out.write(n and 0xff) }
            }
            out.write(content)
            return out.toByteArray()
        }

        private fun seq(vararg parts: ByteArray) = tlv(0x30, parts.fold(ByteArray(0)) { a, b -> a + b })

        private fun utcTime(d: Date): ByteArray {
            val f = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
            return tlv(0x17, f.format(d).toByteArray(Charsets.US_ASCII))
        }

        private fun selfSignedCert(spki: ByteArray, key: PrivateKey): ByteArray {
            val sha256WithRsa = seq(
                byteArrayOf(0x06, 0x09, 0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x01, 0x0B),
                byteArrayOf(0x05, 0x00),
            )
            val name = seq(tlv(0x31, seq(byteArrayOf(0x06, 0x03, 0x55, 0x04, 0x03), tlv(0x0C, "CodeNest".toByteArray()))))
            val now = System.currentTimeMillis()
            val tbs = seq(
                byteArrayOf(0xA0.toByte(), 0x03, 0x02, 0x01, 0x02), // v3
                tlv(0x02, BigInteger(63, SecureRandom()).add(BigInteger.ONE).toByteArray()),
                sha256WithRsa,
                name,
                seq(utcTime(Date(now - TimeUnit.DAYS.toMillis(1))), tlv(0x17, "491231235959Z".toByteArray())),
                name,
                spki,
            )
            val sig = Signature.getInstance("SHA256withRSA").run { initSign(key); update(tbs); sign() }
            return seq(tbs, sha256WithRsa, tlv(0x03, byteArrayOf(0) + sig))
        }
    }
}
