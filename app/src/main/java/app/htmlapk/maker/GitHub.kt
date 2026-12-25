package app.htmlapk.maker

import android.util.Base64
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

class GhError(msg: String) : Exception(msg)

/** Tiny GitHub REST client: upload job files, start the workflow, poll, download the APK. */
class GitHub(private val token: String, private val owner: String, private val repo: String) {

    private class Resp(val code: Int, val body: ByteArray, val location: String?)

    private fun base() = "https://api.github.com/repos/$owner/$repo"

    private fun call(method: String, url: String, body: ByteArray? = null): Resp {
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = method
        c.instanceFollowRedirects = false
        c.connectTimeout = 30_000
        c.readTimeout = 180_000
        c.setRequestProperty("Authorization", "Bearer $token")
        c.setRequestProperty("Accept", "application/vnd.github+json")
        c.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
        if (body != null) {
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.setFixedLengthStreamingMode(body.size)
            c.outputStream.use { it.write(body) }
        }
        val code = c.responseCode
        val loc = c.getHeaderField("Location")
        val stream = if (code >= 400) c.errorStream else c.inputStream
        val bytes = try { stream?.use { it.readBytes() } ?: ByteArray(0) } catch (e: Exception) { ByteArray(0) }
        return Resp(code, bytes, loc)
    }

    private fun ok(r: Resp, what: String): Resp {
        if (r.code in 200..299 || r.code == 302) return r
        val msg = try { JSONObject(String(r.body, Charsets.UTF_8)).optString("message") } catch (e: Exception) { "" }
        throw GhError(
            when (r.code) {
                401 -> "टोकन ग़लत या पुराना है ($what)"
                403 -> "अनुमति नहीं मिली ($what): $msg"
                404 -> "नहीं मिला ($what): रिपॉज़िटरी का नाम और टोकन की अनुमतियाँ जाँचिए"
                else -> "GitHub त्रुटि ${r.code} ($what): $msg"
            }
        )
    }

    private fun fetch(url: String): ByteArray {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 30_000
        c.readTimeout = 180_000
        if (c.responseCode !in 200..299) throw GhError("डाउनलोड त्रुटि ${c.responseCode}")
        return c.inputStream.use { it.readBytes() }
    }

    private fun json(r: Resp) = JSONObject(String(r.body, Charsets.UTF_8))

    fun defaultBranch(): String =
        json(ok(call("GET", base()), "रिपॉज़िटरी")).optString("default_branch", "main")

    fun putFile(path: String, data: ByteArray, message: String, branch: String) {
        val get = call("GET", "${base()}/contents/$path?ref=$branch")
        val sha = if (get.code == 200) json(get).optString("sha") else ""
        val j = JSONObject()
            .put("message", message)
            .put("content", Base64.encodeToString(data, Base64.NO_WRAP))
            .put("branch", branch)
        if (sha.isNotEmpty()) j.put("sha", sha)
        ok(call("PUT", "${base()}/contents/$path", j.toString().toByteArray(Charsets.UTF_8)), "अपलोड $path")
    }

    fun dispatch(branch: String, job: String) {
        val j = JSONObject().put("ref", branch).put("inputs", JSONObject().put("job", job))
        ok(call("POST", "${base()}/actions/workflows/remote-build.yml/dispatches", j.toString().toByteArray(Charsets.UTF_8)), "बिल्ड शुरू करना")
    }

    fun findRun(job: String): JSONObject? {
        val arr = json(ok(call("GET", "${base()}/actions/runs?event=workflow_dispatch&per_page=20"), "runs")).optJSONArray("workflow_runs") ?: return null
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            if (o.optString("display_title") == "build-$job" || o.optString("name") == "build-$job") return o
        }
        return null
    }

    fun cancel(runId: Long) {
        call("POST", "${base()}/actions/runs/$runId/cancel", "{}".toByteArray())
    }

    fun run(id: Long): JSONObject = json(ok(call("GET", "${base()}/actions/runs/$id"), "run"))

    private fun zipBody(r: Resp): ByteArray = if (r.code == 302 && r.location != null) fetch(r.location) else r.body

    fun downloadApk(runId: Long): ByteArray {
        val list = json(ok(call("GET", "${base()}/actions/runs/$runId/artifacts"), "artifacts")).optJSONArray("artifacts")
        if (list == null || list.length() == 0) throw GhError("बिल्ड में APK नहीं मिली")
        val id = list.getJSONObject(0).getLong("id")
        val zip = zipBody(ok(call("GET", "${base()}/actions/artifacts/$id/zip"), "APK डाउनलोड"))
        var best: ByteArray? = null
        ZipInputStream(ByteArrayInputStream(zip)).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                if (!e.isDirectory && e.name.endsWith(".apk")) {
                    val b = z.readBytes()
                    if (best == null || b.size > best!!.size) best = b
                }
            }
        }
        return best ?: throw GhError("आर्टिफ़ैक्ट में .apk नहीं मिली")
    }

    fun logTail(runId: Long): String {
        val zip = zipBody(ok(call("GET", "${base()}/actions/runs/$runId/logs"), "लॉग"))
        val entries = ArrayList<Pair<String, String>>()
        ZipInputStream(ByteArrayInputStream(zip)).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                if (!e.isDirectory) entries.add(e.name to String(z.readBytes(), Charsets.UTF_8))
            }
        }
        val pick = entries.firstOrNull { it.first.contains("/") && it.second.contains("##[error]") }
            ?: entries.maxByOrNull { it.second.length }
            ?: return "(लॉग खाली है)"
        return pick.second.takeLast(6000)
    }
}
