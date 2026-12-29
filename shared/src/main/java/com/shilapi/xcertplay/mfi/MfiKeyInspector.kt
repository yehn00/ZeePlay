/*
 * XcertPlay / ZeePlay — Zeekr 8295 UDS-style fixed-length probe for the MFi
 * identity. GPLv3 (see LICENSE).
 */
package com.shilapi.xcertplay.mfi

import android.content.Context
import java.io.File
import java.security.KeyFactory
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.ECPublicKey
import java.security.spec.PKCS8EncodedKeySpec

/**
 * Inspect the packaged MFi identity without throwing.
 *
 * The controller used to fail with a single opaque exception when the identity
 * was missing or mismatched. This splits the answer into the four facts that
 * matter — where it came from, which curve, whether the private key matches the
 * certificate, and how many bytes the certificate is — so a field log names the
 * cause instead of "could not connect".
 *
 * The identity is searched in the same order the controller uses:
 *   assets/offline-mfi/{identity.pk8,certificate.p7b}   (bundled build)
 *   noBackupFilesDir/offline-mfi/{identity.pk8,certificate.p7b}
 */
data class MfiKeyState(
    val source: String,
    val curve: String?,
    val issuer: String?,
    val subject: String?,
    val certificateBytes: Int,
    val keyMatches: Boolean,
    val failure: String?,
) {
    val usable: Boolean get() = failure == null && keyMatches && curve == "P-256"

    fun diagnoseLine(): String = buildString {
        append("mfi-key source=").append(source)
        append(" curve=").append(curve ?: "?")
        append(" keyMatches=").append(keyMatches)
        append(" certBytes=").append(certificateBytes)
        append(" subject=").append(subject ?: "?")
        append(" issuer=").append(issuer ?: "?")
        append(" usable=").append(usable)
        if (failure != null) append(" failure=").append(failure)
    }
}

object MfiKeyInspector {

    private const val MAX_FILE_BYTES = LocalMfiAuthenticationClient.MAX_FILE_BYTES

    private const val P256_ORDER =
        "ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551"

    /** Resolve the first usable identity; a miss is described, never thrown. */
    fun resolve(context: Context): MfiKeyState {
        val directory = File(context.noBackupFilesDir, LocalMfiAuthenticationClient.DIRECTORY)
        val fromAssets = inspect(
            readAsset(context, "${LocalMfiAuthenticationClient.DIRECTORY}/identity.pk8")
                ?: readAsset(context, "identity.pk8"),
            readAsset(context, "${LocalMfiAuthenticationClient.DIRECTORY}/certificate.p7b")
                ?: readAsset(context, "certificate.p7b"),
            "assets",
        )
        if (fromAssets.usable) return fromAssets

        val fromDirectory = inspect(
            readFile(File(directory, "identity.pk8")),
            readFile(File(directory, "certificate.p7b")),
            "noBackupDir",
        )
        return if (fromDirectory.usable) fromDirectory else fromAssets
    }

    private fun readAsset(context: Context, name: String): ByteArray? = runCatching {
        context.assets.open(name).use { stream ->
            val output = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(1024)
            while (true) {
                val count = stream.read(buffer)
                if (count < 0) break
                require(output.size() + count <= MAX_FILE_BYTES) { "identity asset is too large" }
                output.write(buffer, 0, count)
            }
            require(output.size() > 0) { "identity asset is empty" }
            output.toByteArray()
        }
    }.getOrNull()

    private fun readFile(file: File): ByteArray? = runCatching {
        require(file.isFile) { "${file.name} is missing" }
        require(file.length() in 1..MAX_FILE_BYTES.toLong()) { "${file.name} has an invalid size" }
        file.readBytes()
    }.getOrNull()

    private fun inspect(key: ByteArray?, certificate: ByteArray?, source: String): MfiKeyState {
        if (key == null) {
            return MfiKeyState(source, null, null, null, 0, false, "identity.pk8 is missing or unreadable")
        }
        if (certificate == null) {
            return MfiKeyState(source, null, null, null, 0, false, "certificate.p7b is missing or unreadable")
        }
        return try {
            val privateKey = KeyFactory.getInstance("EC")
                .generatePrivate(PKCS8EncodedKeySpec(key.copyOf()))
            val certificates = CertificateFactory.getInstance("X.509")
                .generateCertificates(certificate.inputStream())
                .toList()
            if (certificates.size != 1) {
                return MfiKeyState(
                    source, null, null, null, certificate.size, false,
                    "expected one accessory certificate, found ${certificates.size}",
                )
            }
            val x509 = certificates.single() as X509Certificate
            val issuer = x509.issuerX500Principal?.name
            val subject = x509.subjectX500Principal?.name
            val publicKey = x509.publicKey as? ECPublicKey
                ?: return MfiKeyState(
                    source, null, issuer, subject, certificate.size, false,
                    "accessory certificate does not carry an EC public key",
                )

            // BigInteger.toString(16) is lowercase with no leading zeros for a
            // positive value, which is the form the constant uses. Compare
            // case-insensitively so a JCE that formats differently still passes.
            val orderHex = publicKey.params.order.toString(16)
            val curve = if (orderHex.equals(P256_ORDER, ignoreCase = true)) "P-256" else orderHex

            val challenge = ByteArray(32).also(SecureRandom()::nextBytes)
            val signer = Signature.getInstance("NONEwithECDSA")
            signer.initSign(privateKey)
            signer.update(challenge)
            val signature = signer.sign()
            val verifier = Signature.getInstance("NONEwithECDSA")
            verifier.initVerify(publicKey)
            verifier.update(challenge)
            val matches = verifier.verify(signature)

            MfiKeyState(
                source = source,
                curve = curve,
                issuer = issuer,
                subject = subject,
                certificateBytes = certificate.size,
                keyMatches = matches,
                failure = when {
                    curve != "P-256" -> "accessory certificate is not P-256 (curve order $orderHex)"
                    !matches -> "private key does not match the certificate"
                    else -> null
                },
            )
        } catch (error: Throwable) {
            MfiKeyState(
                source, null, null, null, certificate.size, false,
                "${error.javaClass.simpleName}: ${error.message}",
            )
        }
    }
}