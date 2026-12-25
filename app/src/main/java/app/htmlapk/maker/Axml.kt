package app.htmlapk.maker

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Minimal binary-AndroidManifest patcher: rewrites the string pool only. */
object Axml {

    class ManifestEdit(
        val oldPkg: String, val newPkg: String,
        val oldLabel: String, val newLabel: String,
        val oldVersionName: String, val newVersionName: String,
        val newVersionCode: Int,
        val disabledPerms: Set<String>
    )

    fun patch(src: ByteArray, e: ManifestEdit): ByteArray =
        rewrite(src, e.newVersionCode) { s ->
            when {
                s == e.oldPkg -> e.newPkg
                s.startsWith("${e.oldPkg}.") -> e.newPkg + s.substring(e.oldPkg.length)
                s == e.oldLabel -> e.newLabel
                s == e.oldVersionName -> e.newVersionName
                s in e.disabledPerms -> "com.chayan.disabled." + s.substringAfterLast('.')
                else -> s
            }
        }

    /** Sets android:versionCode (an integer attribute on <manifest>) in the XML tree chunks. */
    private fun patchVersionCode(rest: ByteArray, strings: List<String>, code: Int) {
        val rb = ByteBuffer.wrap(rest).order(ByteOrder.LITTLE_ENDIAN)
        var p = 0
        while (p + 8 <= rest.size) {
            val type = rb.getShort(p).toInt() and 0xffff
            val size = rb.getInt(p + 4)
            if (size <= 0) break
            if (type == 0x0102) {                       // START_ELEMENT
                val nameIdx = rb.getInt(p + 20)
                if (nameIdx in strings.indices && strings[nameIdx] == "manifest") {
                    val attrStart = rb.getShort(p + 24).toInt() and 0xffff
                    val attrSize = rb.getShort(p + 26).toInt() and 0xffff
                    val count = rb.getShort(p + 28).toInt() and 0xffff
                    for (i in 0 until count) {
                        val a = p + 16 + attrStart + i * attrSize
                        val n = rb.getInt(a + 4)
                        if (n in strings.indices && strings[n] == "versionCode") rb.putInt(a + 16, code)
                    }
                    return
                }
            }
            p += size
        }
    }

    private fun rewrite(src: ByteArray, versionCode: Int, map: (String) -> String): ByteArray {
        val bb = ByteBuffer.wrap(src).order(ByteOrder.LITTLE_ENDIAN)
        require(bb.getShort(0).toInt() == 0x0003) { "AndroidManifest AXML नहीं है" }
        val pool = 8
        require(bb.getShort(pool).toInt() == 0x0001) { "String pool नहीं मिला" }
        val headerSize = bb.getShort(pool + 2).toInt() and 0xffff
        val poolSize = bb.getInt(pool + 4)
        val count = bb.getInt(pool + 8)
        val styleCount = bb.getInt(pool + 12)
        val flags = bb.getInt(pool + 16)
        val stringsStart = bb.getInt(pool + 20)
        require(styleCount == 0) { "Styled strings समर्थित नहीं" }
        val utf8 = (flags and 0x100) != 0

        val strings = ArrayList<String>(count)
        for (i in 0 until count) {
            val off = bb.getInt(pool + headerSize + 4 * i)
            var p = pool + stringsStart + off
            if (utf8) {
                p += if ((src[p].toInt() and 0x80) != 0) 2 else 1          // char length (skip)
                val b0 = src[p].toInt() and 0xff
                val blen: Int
                if ((b0 and 0x80) != 0) {
                    blen = ((b0 and 0x7f) shl 8) or (src[p + 1].toInt() and 0xff); p += 2
                } else {
                    blen = b0; p += 1
                }
                strings.add(String(src, p, blen, Charsets.UTF_8))
            } else {
                var len = bb.getShort(p).toInt() and 0xffff
                p += 2
                if ((len and 0x8000) != 0) {
                    len = ((len and 0x7fff) shl 16) or (bb.getShort(p).toInt() and 0xffff); p += 2
                }
                strings.add(String(src, p, len * 2, Charsets.UTF_16LE))
            }
        }

        val body = ByteArrayOutputStream()
        val offs = IntArray(count)
        fun w16(v: Int) { body.write(v and 0xff); body.write((v shr 8) and 0xff) }
        fun len8(n: Int) { if (n > 0x7f) { body.write((n shr 8) or 0x80); body.write(n and 0xff) } else body.write(n) }
        for ((i, old) in strings.withIndex()) {
            val s = map(old)
            offs[i] = body.size()
            if (utf8) {
                val bytes = s.toByteArray(Charsets.UTF_8)
                len8(s.length); len8(bytes.size); body.write(bytes); body.write(0)
            } else {
                val n = s.length
                if (n > 0x7fff) { w16((n shr 16) or 0x8000); w16(n and 0xffff) } else w16(n)
                body.write(s.toByteArray(Charsets.UTF_16LE)); w16(0)
            }
        }
        while (body.size() % 4 != 0) body.write(0)
        val bodyBytes = body.toByteArray()

        val head = ByteBuffer.allocate(28 + 4 * count).order(ByteOrder.LITTLE_ENDIAN)
        head.putShort(1); head.putShort(28)
        head.putInt(28 + 4 * count + bodyBytes.size)
        head.putInt(count); head.putInt(0)
        head.putInt(flags and 1.inv())                 // pool no longer sorted
        head.putInt(28 + 4 * count); head.putInt(0)
        for (o in offs) head.putInt(o)

        val rest = src.copyOfRange(pool + poolSize, src.size)
        patchVersionCode(rest, strings, versionCode)
        val out = ByteBuffer.allocate(8 + head.capacity() + bodyBytes.size + rest.size).order(ByteOrder.LITTLE_ENDIAN)
        out.putShort(3); out.putShort(8)
        out.putInt(out.capacity())
        out.put(head.array()); out.put(bodyBytes); out.put(rest)
        return out.array()
    }
}
