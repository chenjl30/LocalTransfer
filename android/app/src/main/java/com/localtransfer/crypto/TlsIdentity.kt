package com.localtransfer.crypto

import okhttp3.OkHttpClient
import org.bouncycastle.asn1.x500.X500NameBuilder
import org.bouncycastle.asn1.x500.style.BCStyle
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.ExtendedKeyUsage
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.asn1.x509.KeyPurposeId
import org.bouncycastle.asn1.x509.KeyUsage
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.math.BigInteger
import java.net.Proxy
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date
import java.util.Locale
import java.util.UUID
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.KeyManager
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

class TlsIdentity(
    val certificate: X509Certificate,
    val privateKey: PrivateKey
) {
    val fingerprintSha256: String = certFingerprintSha256(certificate)

    fun createServerSslContext(): SSLContext {
        val acceptAnyClientTrustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) {
                if (chain.isNullOrEmpty()) {
                    throw CertificateException("Client presented an empty certificate chain")
                }
            }

            override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) {
                // Unused on server side
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }

        return SSLContext.getInstance("TLS").apply {
            init(
                buildKeyManagers(),
                arrayOf<TrustManager>(acceptAnyClientTrustManager),
                SecureRandom()
            )
        }
    }

    fun createClientSslContext(expectedServerFingerprint: String?): Pair<SSLContext, X509TrustManager> {
        val normalizedExpected = expectedServerFingerprint?.trim()?.lowercase(Locale.US)
        val trustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) {
                // Unused on client side
            }

            override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) {
                if (chain.isNullOrEmpty()) {
                    throw CertificateException("Server presented an empty certificate chain")
                }
                if (normalizedExpected != null) {
                    val actual = certFingerprintSha256(chain[0])
                    if (actual != normalizedExpected) {
                        throw CertificateException(
                            "Server certificate fingerprint mismatch: expected=$normalizedExpected actual=$actual"
                        )
                    }
                }
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }

        val sslContext = SSLContext.getInstance("TLS").apply {
            init(
                buildKeyManagers(),
                arrayOf<TrustManager>(trustManager),
                SecureRandom()
            )
        }
        return sslContext to trustManager
    }

    fun createPinnedOkHttpClient(expectedServerFingerprint: String?): OkHttpClient {
        val (sslContext, trustManager) = createClientSslContext(expectedServerFingerprint)
        return OkHttpClient.Builder()
            .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
            .sslSocketFactory(sslContext.socketFactory, trustManager)
            .hostnameVerifier(HostnameVerifier { _, _ -> true })
            .proxy(Proxy.NO_PROXY)
            .build()
    }

    private fun buildKeyManagers(): Array<KeyManager> {
        val password = KEYSTORE_PASSWORD.toCharArray()
        val keyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setKeyEntry(KEY_ALIAS, privateKey, password, arrayOf(certificate))
        }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(keyStore, password)
        }
        return kmf.keyManagers
    }

    companion object {
        private const val CERT_FILE_NAME = "cert.der"
        private const val KEY_FILE_NAME = "key.pkcs8"
        private const val KEY_ALIAS = "localtransfer"
        private const val KEYSTORE_PASSWORD = "localtransfer"
        private const val VALIDITY_PAST_SKEW_MS = 24L * 3600L * 1000L
        private const val VALIDITY_TEN_YEARS_MS = 3650L * 24L * 3600L * 1000L
        private val HEX_CHARS = "0123456789abcdef".toCharArray()
        private val ioLock = Any()

        fun loadOrGenerate(dir: File, deviceId: String): TlsIdentity = synchronized(ioLock) {
            val certFile = File(dir, CERT_FILE_NAME)
            val keyFile = File(dir, KEY_FILE_NAME)

            if (certFile.isFile && keyFile.isFile) {
                val certBytes = certFile.readBytes()
                val keyBytes = keyFile.readBytes()
                val cert = CertificateFactory.getInstance("X.509")
                    .generateCertificate(ByteArrayInputStream(certBytes)) as X509Certificate
                val privateKey = KeyFactory.getInstance("EC")
                    .generatePrivate(PKCS8EncodedKeySpec(keyBytes))
                return TlsIdentity(cert, privateKey)
            }

            if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory) {
                throw IllegalStateException("Failed to create TLS identity directory: ${dir.absolutePath}")
            }

            val identity = generateSelfSigned(deviceId)
            writeAtomic(keyFile, identity.privateKey.encoded, restrictPermissions = true)
            writeAtomic(certFile, identity.certificate.encoded, restrictPermissions = false)
            return identity
        }

        fun certFingerprintSha256(cert: X509Certificate): String =
            certFingerprintSha256(cert.encoded)

        fun certFingerprintSha256(certDer: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(certDer)
            val out = CharArray(digest.size * 2)
            for (i in digest.indices) {
                val v = digest[i].toInt() and 0xFF
                out[i * 2] = HEX_CHARS[v ushr 4]
                out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
            }
            return String(out)
        }

        private fun generateSelfSigned(deviceId: String): TlsIdentity {
            val secureRandom = SecureRandom()
            val keyPairGenerator = KeyPairGenerator.getInstance("EC")
            keyPairGenerator.initialize(ECGenParameterSpec("secp256r1"), secureRandom)
            val keyPair = keyPairGenerator.generateKeyPair()

            val nowMs = System.currentTimeMillis()
            val notBefore = Date(nowMs - VALIDITY_PAST_SKEW_MS)
            val notAfter = Date(nowMs + VALIDITY_TEN_YEARS_MS)

            val rawSerial = BigInteger(127, secureRandom)
            val serial = if (rawSerial == BigInteger.ZERO) BigInteger.ONE else rawSerial

            val subject = X500NameBuilder(BCStyle.INSTANCE)
                .addRDN(BCStyle.CN, "localtransfer-$deviceId")
                .build()

            val certBuilder = JcaX509v3CertificateBuilder(
                subject,
                serial,
                notBefore,
                notAfter,
                subject,
                keyPair.public
            )

            certBuilder.addExtension(
                Extension.basicConstraints,
                true,
                BasicConstraints(false)
            )
            certBuilder.addExtension(
                Extension.keyUsage,
                true,
                KeyUsage(KeyUsage.digitalSignature or KeyUsage.keyAgreement)
            )
            certBuilder.addExtension(
                Extension.extendedKeyUsage,
                false,
                ExtendedKeyUsage(
                    arrayOf(
                        KeyPurposeId.id_kp_serverAuth,
                        KeyPurposeId.id_kp_clientAuth
                    )
                )
            )
            certBuilder.addExtension(
                Extension.subjectAlternativeName,
                false,
                GeneralNames(
                    arrayOf(
                        GeneralName(GeneralName.dNSName, "localhost"),
                        GeneralName(GeneralName.iPAddress, "127.0.0.1")
                    )
                )
            )

            // Deliberately use the platform default JCA provider (never "BC") so Android's
            // stripped built-in BC provider cannot shadow BouncyCastle.
            val signer = JcaContentSignerBuilder("SHA256withECDSA").build(keyPair.private)
            val holder = certBuilder.build(signer)
            val cert = CertificateFactory.getInstance("X.509")
                .generateCertificate(ByteArrayInputStream(holder.encoded)) as X509Certificate

            return TlsIdentity(cert, keyPair.private)
        }

        private fun writeAtomic(dest: File, bytes: ByteArray, restrictPermissions: Boolean) {
            val parent = dest.parentFile
                ?: throw IllegalStateException("Destination has no parent directory: ${dest.absolutePath}")
            if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
                throw IllegalStateException("Failed to create parent directory: ${parent.absolutePath}")
            }

            val tmp = File(parent, ".${dest.name}.${UUID.randomUUID()}.tmp")
            try {
                FileOutputStream(tmp).use { fos ->
                    fos.write(bytes)
                    fos.fd.sync()
                }
                if (restrictPermissions) {
                    tmp.setReadable(false, false)
                    tmp.setReadable(true, true)
                    tmp.setWritable(false, false)
                    tmp.setWritable(true, true)
                }
                try {
                    Files.move(
                        tmp.toPath(),
                        dest.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE
                    )
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(
                        tmp.toPath(),
                        dest.toPath(),
                        StandardCopyOption.REPLACE_EXISTING
                    )
                }
            } catch (e: Exception) {
                tmp.delete()
                throw e
            }
        }
    }
}
