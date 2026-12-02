package dev.clynomious.thermoscope.adb

import android.content.Context
import android.os.Build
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
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import java.util.Date
import java.util.Random

/** Host identity used by Android's built-in Wireless debugging pairing protocol. */
class ThermoAdbConnectionManager(context: Context) : AbsAdbConnectionManager() {
    private val identityDirectory = File(context.applicationContext.filesDir, "adb-host").apply {
        check(exists() || mkdirs()) { "Cannot create the private ADB key directory." }
    }
    private val privateKeyFile = File(identityDirectory, "host-private.pk8")
    private val certificateFile = File(identityDirectory, "host-certificate.pem")
    private var privateKey: PrivateKey
    private var certificate: Certificate

    init {
        setApi(Build.VERSION.SDK_INT)
        val loaded = runCatching {
            loadPrivateKey() to loadCertificate()
        }.getOrNull()
        if (loaded != null) {
            privateKey = loaded.first
            certificate = loaded.second
        } else {
            val generated = createIdentity()
            privateKey = generated.first
            certificate = generated.second
            saveIdentity(privateKey, certificate)
        }
        setThrowOnUnauthorised(true)
    }

    val hasSavedIdentity: Boolean
        get() = privateKeyFile.isFile && certificateFile.isFile

    override fun getPrivateKey(): PrivateKey = privateKey

    override fun getCertificate(): Certificate = certificate

    override fun getDeviceName(): String = "ThermoScope"

    private fun createIdentity(): Pair<PrivateKey, Certificate> {
        val generator = KeyPairGenerator.getInstance("RSA")
        generator.initialize(2048, SecureRandom())
        val pair = generator.generateKeyPair()
        val now = System.currentTimeMillis()
        val notBefore = Date(now - DAY_MILLIS)
        val notAfter = Date(now + CERTIFICATE_LIFETIME_MILLIS)
        val algorithmName = "SHA512withRSA"
        val x500Name = X500Name("CN=ThermoScope ADB")
        val extensions = CertificateExtensions().apply {
            set("SubjectKeyIdentifier", SubjectKeyIdentifierExtension(KeyIdentifier(pair.public).identifier))
            set("PrivateKeyUsage", PrivateKeyUsageExtension(notBefore, notAfter))
        }
        val info = X509CertInfo().apply {
            set("version", CertificateVersion(2))
            set("serialNumber", CertificateSerialNumber(Random().nextInt() and Int.MAX_VALUE))
            set("algorithmID", CertificateAlgorithmId(AlgorithmId.get(algorithmName)))
            set("subject", CertificateSubjectName(x500Name))
            set("key", CertificateX509Key(pair.public))
            set("validity", CertificateValidity(notBefore, notAfter))
            set("issuer", CertificateIssuerName(x500Name))
            set("extensions", extensions)
        }
        return pair.private to X509CertImpl(info).apply { sign(pair.private, algorithmName) }
    }

    private fun saveIdentity(key: PrivateKey, cert: Certificate) {
        FileOutputStream(privateKeyFile).use { stream -> stream.write(key.encoded) }
        val pem = buildString {
            append("-----BEGIN CERTIFICATE-----\n")
            append(Base64.getMimeEncoder(64, byteArrayOf('\n'.code.toByte())).encodeToString(cert.encoded))
            append("\n-----END CERTIFICATE-----\n")
        }
        FileOutputStream(certificateFile).use { stream -> stream.write(pem.toByteArray(Charsets.US_ASCII)) }
    }

    private fun loadPrivateKey(): PrivateKey {
        val encoded = FileInputStream(privateKeyFile).use { it.readBytes() }
        return KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(encoded))
    }

    private fun loadCertificate(): Certificate =
        FileInputStream(certificateFile).use { CertificateFactory.getInstance("X.509").generateCertificate(it) }

    private companion object {
        const val DAY_MILLIS = 24L * 60 * 60 * 1_000
        const val CERTIFICATE_LIFETIME_MILLIS = 365L * DAY_MILLIS * 10
    }
}

