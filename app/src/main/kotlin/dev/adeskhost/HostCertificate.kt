package dev.adeskhost

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import org.bouncycastle.asn1.ASN1Integer
import org.bouncycastle.asn1.DERBitString
import org.bouncycastle.asn1.DERSequence
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.AlgorithmIdentifier
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.ExtendedKeyUsage
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.ExtensionsGenerator
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.asn1.x509.KeyPurposeId
import org.bouncycastle.asn1.x509.KeyUsage
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
import org.bouncycastle.asn1.x509.Time
import org.bouncycastle.asn1.x509.V3TBSCertificateGenerator
import org.bouncycastle.asn1.x9.X9ObjectIdentifiers
import java.io.File
import java.math.BigInteger
import java.net.Inet4Address
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.Date
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

internal class HostCertificate(context: Context) {
    private val certificateFile = AtomicFile(File(context.noBackupFilesDir, "viewer-ca.der"))

    fun forAddress(address: Inet4Address): SSLContext = synchronized(authorityLock) {
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!keys.containsAlias(KEY_ALIAS)) {
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply {
                initialize(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    .setDigests(KeyProperties.DIGEST_SHA256)
                    .build())
                generateKeyPair()
            }
        }
        val issuerKey = keys.getKey(KEY_ALIAS, null) as PrivateKey
        val issuerPublic = keys.getCertificate(KEY_ALIAS).publicKey
        val authority = loadAuthority(issuerPublic) ?: issueAuthority(issuerPublic, issuerKey)
        serverContext(address, authority, issuerKey)
    }

    fun export(): ByteArray? = try {
        val encoded = certificateFile.readFully()
        val content = Base64.getMimeEncoder(64, byteArrayOf(10)).encodeToString(encoded)
        "-----BEGIN CERTIFICATE-----\n$content\n-----END CERTIFICATE-----\n".toByteArray(Charsets.US_ASCII)
    } catch (_: java.io.FileNotFoundException) {
        null
    }

    private fun loadAuthority(publicKey: PublicKey): X509Certificate? = runCatching {
        val certificate = certificateFile.openRead().use {
            CertificateFactory.getInstance("X.509").generateCertificate(it) as X509Certificate
        }
        certificate.checkValidity()
        certificate.verify(publicKey)
        check(certificate.publicKey == publicKey)
        certificate
    }.getOrNull()

    private fun issueAuthority(publicKey: PublicKey, privateKey: PrivateKey): X509Certificate {
        val certificate = Certificates.authority(publicKey, privateKey)
        val output = certificateFile.startWrite()
        try {
            output.write(certificate.encoded)
            certificateFile.finishWrite(output)
        } catch (failure: Exception) {
            certificateFile.failWrite(output)
            throw failure
        }
        return certificate
    }

    companion object {
        private const val KEY_ALIAS = "adeskhost-viewer-ca-v1"
        private val authorityLock = Any()

        fun serverContext(address: Inet4Address, authority: X509Certificate, key: PrivateKey): SSLContext {
            val pair = KeyPairGenerator.getInstance("EC").apply {
                initialize(ECGenParameterSpec("secp256r1"))
            }.generateKeyPair()
            val server = Certificates.server(address, pair.public, authority, key)
            val password = CharArray(0)
            val keyStore = KeyStore.getInstance("PKCS12").apply {
                load(null)
                setKeyEntry("host", pair.private, password, arrayOf(server, authority))
            }
            val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
                init(keyStore, password)
            }
            return SSLContext.getInstance("TLS").apply { init(managers.keyManagers, null, null) }
        }
    }
}

internal object Certificates {
    private val random = SecureRandom()
    private val authorityName = X500Name("CN=ADeskHost Viewer CA")
    private const val DAY_MILLIS = 86_400_000L

    fun authority(publicKey: PublicKey, privateKey: PrivateKey): X509Certificate {
        val now = System.currentTimeMillis()
        return issue(authorityName, authorityName, publicKey, privateKey, now, now + 3650 * DAY_MILLIS) {
            addExtension(Extension.basicConstraints, true, BasicConstraints(0))
            addExtension(Extension.keyUsage, true, KeyUsage(KeyUsage.keyCertSign or KeyUsage.cRLSign))
        }
    }

    fun server(
        ip: Inet4Address, publicKey: PublicKey, issuer: X509Certificate, issuerKey: PrivateKey,
    ): X509Certificate {
        val host = checkNotNull(ip.hostAddress)
        val now = System.currentTimeMillis()
        val issuerName = X500Name.getInstance(issuer.subjectX500Principal.encoded)
        return issue(issuerName, X500Name("CN=$host"), publicKey, issuerKey, now, minOf(now + 30 * DAY_MILLIS, issuer.notAfter.time)) {
            addExtension(Extension.basicConstraints, true, BasicConstraints(false))
            addExtension(Extension.keyUsage, true, KeyUsage(KeyUsage.digitalSignature))
            addExtension(Extension.extendedKeyUsage, false, ExtendedKeyUsage(KeyPurposeId.id_kp_serverAuth))
            addExtension(Extension.subjectAlternativeName, false, GeneralNames(GeneralName(GeneralName.iPAddress, host)))
        }
    }

    private fun issue(
        issuer: X500Name, subject: X500Name, publicKey: PublicKey, issuerKey: PrivateKey,
        now: Long, expires: Long, extensions: ExtensionsGenerator.() -> Unit,
    ): X509Certificate {
        val algorithm = AlgorithmIdentifier(X9ObjectIdentifiers.ecdsa_with_SHA256)
        val body = V3TBSCertificateGenerator().apply {
            setSerialNumber(ASN1Integer(BigInteger(159, random).setBit(158)))
            setSignature(algorithm)
            setIssuer(issuer)
            setSubject(subject)
            setStartDate(Time(Date(now - DAY_MILLIS)))
            setEndDate(Time(Date(expires)))
            setSubjectPublicKeyInfo(SubjectPublicKeyInfo.getInstance(publicKey.encoded))
            setExtensions(ExtensionsGenerator().apply(extensions).generate())
        }.generateTBSCertificate()
        val signature = Signature.getInstance("SHA256withECDSA").apply {
            initSign(issuerKey)
            update(body.encoded)
        }.sign()
        val encoded = DERSequence(arrayOf(body, algorithm, DERBitString(signature))).encoded
        return CertificateFactory.getInstance("X.509").generateCertificate(encoded.inputStream()) as X509Certificate
    }
}
