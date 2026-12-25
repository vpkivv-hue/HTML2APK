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
import org.json.JSONObject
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
    private const val OLD_VERSION_NAME = "1.0.0-maker"

    class Options(
        val appName: String, val pkg: String,
        val versionName: String, val versionCode: Int,
        val icon: Bitmap?,
        val orientation: String, val fullscreen: Boolean, val keepOn: Boolean,
        val mic: Boolean, val camera: Boolean
    )

    fun build(ctx: Context, files: Map<String, ByteArray>, o: Options, out: File) {
        val tmp = File(ctx.cacheDir, "unsigned.apk")
        tmp.delete(); out.delete()

        val disabled = HashSet<String>()
        if (!o.mic) { disabled += "android.permission.RECORD_AUDIO"; disabled += "android.permission.MODIFY_AUDIO_SETTINGS" }
        if (!o.camera) disabled += "android.permission.CAMERA"
        disabled += "android.permission.FOREGROUND_SERVICE"
        disabled += "android.permission.FOREGROUND_SERVICE_DATA_SYNC"
        disabled += "android.permission.POST_NOTIFICATIONS"
        val edit = Axml.ManifestEdit(
            ctx.packageName, o.pkg, OLD_LABEL, o.appName,
            OLD_VERSION_NAME, o.versionName, o.versionCode, disabled
        )
        val cfg = JSONObject()
            .put("orientation", o.orientation).put("fullscreen", o.fullscreen).put("keepOn", o.keepOn)
            .put("mic", o.mic).put("camera", o.camera)
            .toString().toByteArray(Charsets.UTF_8)
        val icon = o.icon

        ZipFile(ctx.applicationInfo.sourceDir).use { zf ->
            AlignedZip(FileOutputStream(tmp)).use { z ->
                for (e in zf.entries()) {
                    val n = e.name
                    if (e.isDirectory || n.startsWith("assets/app/") || n == "assets/app_config.json" || isSignatureFile(n)) continue
                    val data = zf.getInputStream(e).use { it.readBytes() }
                    when {
                        n == "AndroidManifest.xml" -> z.deflated(n, Axml.patch(data, edit))
                        icon != null && isLauncherIcon(n, data) -> z.deflated(n, scaledPng(icon, data))
                        n == "resources.arsc" -> z.stored(n, patchArscPackage(data, ctx.packageName, o.pkg))
                        e.method == ZipEntry.STORED -> z.stored(n, data)
                        else -> z.deflated(n, data)
                    }
                }
                z.deflated("assets/app_config.json", cfg)
                for ((p, b) in files) z.deflated("assets/app/$p", b)
            }
        }

        sign(ctx, tmp, out, 29)
        tmp.delete()
    }

    /** Signs any unsigned APK with the phone-held key (v1 + v2). */
    fun sign(ctx: Context, input: File, out: File, minSdk: Int? = null) {
        out.delete()
        val key = Keys.load(ctx)
        val cfg = ApkSigner.SignerConfig.Builder("CHAYAN", key.priv, listOf(key.cert)).build()
        val b = ApkSigner.Builder(listOf(cfg))
            .setInputApk(input)
            .setOutputApk(out)
            .setV1SigningEnabled(true)
            .setV2SigningEnabled(true)
            .setV3SigningEnabled(false)
        if (minSdk != null) b.setMinSdkVersion(minSdk)
        b.build().sign()
    }

    /** resources.arsc keeps the package name in a fixed 256-byte UTF-16 field; update it in place. */
    private fun patchArscPackage(data: ByteArray, oldPkg: String, newPkg: String): ByteArray {
        val nb = newPkg.toByteArray(Charsets.UTF_16LE)
        if (nb.size > 250) return data
        val old = oldPkg.toByteArray(Charsets.UTF_16LE)
        var idx = -1
        var i = 12
        while (i <= data.size - old.size - 2) {
            if (data[i] == old[0]) {
                var m = true
                for (k in old.indices) if (data[i + k] != old[k]) { m = false; break }
                if (m && data[i + old.size].toInt() == 0 && data[i + old.size + 1].toInt() == 0 &&
                    data[i - 12].toInt() == 0x00 && data[i - 11].toInt() == 0x02) { idx = i; break }
            }
            i++
        }
        if (idx < 0 || idx + 256 > data.size) return data
        val out = data.copyOf()
        System.arraycopy(nb, 0, out, idx, nb.size)
        for (k in idx + nb.size until idx + 256) out[k] = 0
        return out
    }

    private fun isSignatureFile(n: String) =
        n == "META-INF/MANIFEST.MF" ||
            (n.startsWith("META-INF/") && (n.endsWith(".SF") || n.endsWith(".RSA") || n.endsWith(".DSA") || n.endsWith(".EC")))

    private val ICON_SIZES = setOf(48, 72, 96, 144, 192)
    private const val TEMPLATE_BLUE = 0xFF1E3A8A.toInt()

    /** Finds the template launcher PNGs even if build tools renamed/shortened resource paths. */
    private fun isLauncherIcon(n: String, data: ByteArray): Boolean {
        if (!n.startsWith("res/") || !n.endsWith(".png")) return false
        if (n.contains("mipmap") && n.endsWith("ic_launcher.png")) return true
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, o)
        if (o.outWidth != o.outHeight || o.outWidth !in ICON_SIZES) return false
        val b = BitmapFactory.decodeByteArray(data, 0, data.size) ?: return false
        return b.getPixel(0, 0) == TEMPLATE_BLUE && b.getPixel(b.width - 1, b.height - 1) == TEMPLATE_BLUE
    }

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
