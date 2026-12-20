package app.htmlapk.maker

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.android.apksig.ApkSigner
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

private class Counting(private val o: OutputStream) : OutputStream() {
    var count = 0L
    override fun write(b: Int) { o.write(b); count++ }
    override fun write(b: ByteArray, off: Int, len: Int) { o.write(b, off, len); count += len }
    override fun flush() = o.flush()
    override fun close() = o.close()
}

/** Zip writer that 4-byte-aligns STORED entries (needed for resources.arsc on Android 11+). */
private class AlignedZip(out: OutputStream) : Closeable {
    private val counter = Counting(out.buffered())
    private val zos = ZipOutputStream(counter)
    private val seen = HashSet<String>()

    fun deflated(name: String, data: ByteArray) {
        if (!seen.add(name)) return
        zos.putNextEntry(ZipEntry(name)); zos.write(data); zos.closeEntry()
    }

    fun stored(name: String, data: ByteArray) {
        if (!seen.add(name)) return
        val e = ZipEntry(name)
        e.method = ZipEntry.STORED
        e.size = data.size.toLong(); e.compressedSize = e.size
        e.crc = CRC32().also { it.update(data) }.value
        val dataStart = counter.count + 30 + name.toByteArray(Charsets.UTF_8).size
        val pad = ((4 - (dataStart % 4)) % 4).toInt()
        if (pad != 0) {
            val extra = ByteArray(pad + 4)
            extra[0] = 0x35; extra[1] = 0xD9.toByte(); extra[2] = pad.toByte()
            e.extra = extra
        }
        zos.putNextEntry(e); zos.write(data); zos.closeEntry()
    }

    override fun close() = zos.close()
}

object ApkBuilder {
    private const val OLD_LABEL = "HTML2APK Maker"

    fun build(ctx: Context, files: Map<String, ByteArray>, appName: String, newPkg: String, icon: Bitmap?, out: File) {
        val tmp = File(ctx.cacheDir, "unsigned.apk")
        tmp.delete(); out.delete()

        ZipFile(ctx.applicationInfo.sourceDir).use { zf ->
            AlignedZip(FileOutputStream(tmp)).use { z ->
                for (e in zf.entries()) {
                    val n = e.name
                    if (e.isDirectory || n.startsWith("assets/app/") || isSignatureFile(n)) continue
                    val data = zf.getInputStream(e).use { it.readBytes() }
                    when {
                        n == "AndroidManifest.xml" ->
                            z.deflated(n, Axml.patch(data, ctx.packageName, newPkg, OLD_LABEL, appName))
                        icon != null && isLauncherPng(n) -> z.deflated(n, scaledPng(icon, data))
                        n == "resources.arsc" || e.method == ZipEntry.STORED -> z.stored(n, data)
                        else -> z.deflated(n, data)
                    }
                }
                for ((p, b) in files) z.deflated("assets/app/$p", b)
            }
        }

        val key = Keys.load(ctx)
        val cfg = ApkSigner.SignerConfig.Builder("CHAYAN", key.priv, listOf(key.cert)).build()
        ApkSigner.Builder(listOf(cfg))
            .setInputApk(tmp)
            .setOutputApk(out)
            .setMinSdkVersion(29)
            .setV1SigningEnabled(true)
            .setV2SigningEnabled(true)
            .setV3SigningEnabled(false)
            .build()
            .sign()
        tmp.delete()
    }

    private fun isSignatureFile(n: String) =
        n == "META-INF/MANIFEST.MF" ||
            (n.startsWith("META-INF/") && (n.endsWith(".SF") || n.endsWith(".RSA") || n.endsWith(".DSA") || n.endsWith(".EC")))

    private fun isLauncherPng(n: String) = n.startsWith("res/") && n.contains("mipmap") && n.endsWith("ic_launcher.png")

    private fun scaledPng(icon: Bitmap, orig: ByteArray): ByteArray {
        val size = BitmapFactory.decodeByteArray(orig, 0, orig.size)?.width ?: 192
        val s = minOf(icon.width, icon.height)
        val square = Bitmap.createBitmap(icon, (icon.width - s) / 2, (icon.height - s) / 2, s, s)
        val scaled = Bitmap.createScaledBitmap(square, size, size, true)
        val bos = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.PNG, 100, bos)
        return bos.toByteArray()
    }
}
