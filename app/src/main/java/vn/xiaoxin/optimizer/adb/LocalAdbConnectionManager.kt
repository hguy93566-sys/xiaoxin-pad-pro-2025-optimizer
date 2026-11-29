package vn.xiaoxin.optimizer.adb

import android.content.Context
import android.os.Build
import android.sun.misc.BASE64Encoder
import android.sun.security.provider.X509Factory
import android.sun.security.x509.AlgorithmId
import android.sun.security.x509.CertificateAlgorithmId
import android.sun.security.x509.CertificateExtensions
import android.sun.security.x509.CertificateIssuerName
import android.sun.security.x509.CertificateSerialNumber
import android.sun.security.x509.CertificateSubjectName
import android.sun.security.x509.CertificateValidity
import android.sun.security.x509.CertificateVersion
import android.sun.security.x509.CertificateX509Key
import android.sun.security.x509.KeyIdentifier
import android.sun.security.x509.PrivateKeyUsageExtension
import android.sun.security.x509.SubjectKeyIdentifierExtension
import android.sun.security.x509.X500Name
import android.sun.security.x509.X509CertImpl
import android.sun.security.x509.X509CertInfo
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date
import java.util.Random

class LocalAdbConnectionManager private constructor(context: Context) : AbsAdbConnectionManager() {

    private val mPrivateKey: PrivateKey
    private val mCertificate: Certificate

    init {
        api = Build.VERSION.SDK_INT
        val loadedKey = readPrivateKey(context)
        val loadedCert = readCertificate(context)

        if (loadedKey != null && loadedCert != null) {
            mPrivateKey = loadedKey
            mCertificate = loadedCert
        } else {
            val keyGen = KeyPairGenerator.getInstance("RSA")
            keyGen.initialize(2048, SecureRandom.getInstance("SHA1PRNG"))
            val keyPair = keyGen.generateKeyPair()
            val publicKey = keyPair.public
            val privateKey = keyPair.private

            val subject = "CN=XiaoxinPadOptimizer"
            val algorithmName = "SHA512withRSA"
            // Valid for 10 years so user only needs to pair Wireless Debugging once
            val expiryDate = System.currentTimeMillis() + 10L * 365 * 24 * 60 * 60 * 1000L

            val extensions = CertificateExtensions()
            extensions.set(
                "SubjectKeyIdentifier",
                SubjectKeyIdentifierExtension(KeyIdentifier(publicKey).identifier)
            )
            val x500Name = X500Name(subject)
            val notBefore = Date()
            val notAfter = Date(expiryDate)
            extensions.set("PrivateKeyUsage", PrivateKeyUsageExtension(notBefore, notAfter))

            val validity = CertificateValidity(notBefore, notAfter)
            val certInfo = X509CertInfo()
            certInfo.set("version", CertificateVersion(2))
            certInfo.set(
                "serialNumber",
                CertificateSerialNumber(Random().nextInt() and Int.MAX_VALUE)
            )
            certInfo.set("algorithmID", CertificateAlgorithmId(AlgorithmId.get(algorithmName)))
            certInfo.set("subject", CertificateSubjectName(x500Name))
            certInfo.set("key", CertificateX509Key(publicKey))
            certInfo.set("validity", validity)
            certInfo.set("issuer", CertificateIssuerName(x500Name))
            certInfo.set("extensions", extensions)

            val certImpl = X509CertImpl(certInfo)
            certImpl.sign(privateKey, algorithmName)

            mPrivateKey = privateKey
            mCertificate = certImpl

            writePrivateKey(context, mPrivateKey)
            writeCertificate(context, mCertificate)
        }
    }

    override fun getPrivateKey(): PrivateKey = mPrivateKey

    override fun getCertificate(): Certificate = mCertificate

    override fun getDeviceName(): String = "XiaoxinPadPro2025-Optimizer"

    companion object {
        @Volatile
        private var INSTANCE: LocalAdbConnectionManager? = null

        fun getInstance(context: Context): LocalAdbConnectionManager {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: LocalAdbConnectionManager(context.applicationContext).also {
                    INSTANCE = it
                }
            }
        }

        private fun readCertificate(context: Context): Certificate? {
            return try {
                val file = File(context.filesDir, "adb_cert.pem")
                if (!file.exists()) return null
                FileInputStream(file).use { fis ->
                    CertificateFactory.getInstance("X.509").generateCertificate(fis)
                }
            } catch (_: Throwable) {
                null
            }
        }

        private fun writeCertificate(context: Context, cert: Certificate) {
            val file = File(context.filesDir, "adb_cert.pem")
            val encoder = BASE64Encoder()
            FileOutputStream(file).use { fos ->
                fos.write(X509Factory.BEGIN_CERT.toByteArray(StandardCharsets.UTF_8))
                fos.write('\n'.code)
                encoder.encode(cert.encoded, fos)
                fos.write('\n'.code)
                fos.write(X509Factory.END_CERT.toByteArray(StandardCharsets.UTF_8))
            }
        }

        private fun readPrivateKey(context: Context): PrivateKey? {
            return try {
                val file = File(context.filesDir, "adb_private.key")
                if (!file.exists()) return null
                val bytes = file.readBytes()
                val keySpec = PKCS8EncodedKeySpec(bytes)
                KeyFactory.getInstance("RSA").generatePrivate(keySpec)
            } catch (_: Throwable) {
                null
            }
        }

        private fun writePrivateKey(context: Context, key: PrivateKey) {
            val file = File(context.filesDir, "adb_private.key")
            file.writeBytes(key.encoded)
        }
    }
}
