package app.htmlapk.maker

import android.content.Context
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** One signing identity for ALL apps you generate. Back it up: a different key = app cannot be updated. */
object Keys {
    class Material(val priv: PrivateKey, val cert: X509Certificate)

    private fun dir(ctx: Context) = File(ctx.filesDir, "sign").apply { mkdirs() }

    fun load(ctx: Context): Material {
        val d = dir(ctx)
        val k = File(d, "key.pk8"); val c = File(d, "cert.der")
        if (!k.exists() || !c.exists()) generate(k, c)
        return parse(k.readBytes(), c.readBytes())
    }

    private fun parse(k: ByteArray, c: ByteArray) = Material(
        KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(k)),
        CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(c)) as X509Certificate
    )

    private fun generate(k: File, c: File) {
        val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val now = System.currentTimeMillis()
        val name = X500Name("CN=Chayan Academy, O=Chayan Academy, C=IN")
        val holder = JcaX509v3CertificateBuilder(
            name, BigInteger.valueOf(now), Date(now - 86_400_000L), Date(now + 36_500L * 86_400_000L), name, kp.public
        ).build(JcaContentSignerBuilder("SHA256withRSA").build(kp.private))
        k.writeBytes(kp.private.encoded)
        c.writeBytes(holder.encoded)
    }

    fun exportZip(ctx: Context): ByteArray {
        load(ctx)
        val d = dir(ctx)
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { z ->
            for (n in listOf("key.pk8", "cert.der")) {
                z.putNextEntry(ZipEntry(n)); z.write(File(d, n).readBytes()); z.closeEntry()
            }
        }
        return bos.toByteArray()
    }

    fun importZip(ctx: Context, bytes: ByteArray) {
        var k: ByteArray? = null; var c: ByteArray? = null
        ZipInputStream(ByteArrayInputStream(bytes)).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                when (e.name) { "key.pk8" -> k = z.readBytes(); "cert.der" -> c = z.readBytes() }
            }
        }
        require(k != null && c != null) { "ज़िप में key.pk8 और cert.der दोनों चाहिए" }
        parse(k!!, c!!)                                   // validate before saving
        val d = dir(ctx)
        File(d, "key.pk8").writeBytes(k!!); File(d, "cert.der").writeBytes(c!!)
    }
}
