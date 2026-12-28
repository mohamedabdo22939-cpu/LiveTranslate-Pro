package com.mohamed.livetranslate

import android.content.Context
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.vosk.Model
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

object VoskModelManager {
    data class Spec(val folder: String, val url: String)

    private fun spec(folder: String) =
        Spec(folder, "https://alphacephei.com/vosk/models/$folder.zip")

    private val specs = mapOf(
        "en" to spec("vosk-model-small-en-us-0.15"),
        "es" to spec("vosk-model-small-es-0.42"),
        "fr" to spec("vosk-model-small-fr-0.22"),
        "de" to spec("vosk-model-small-de-0.15"),
        "it" to spec("vosk-model-small-it-0.22"),
        "pt" to spec("vosk-model-small-pt-0.3"),
        "tr" to spec("vosk-model-small-tr-0.3")
    )

    private val mutex = Mutex()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var cachedModel: Model? = null
    private var cachedFolder: String? = null

    suspend fun ensureModel(
        context: Context,
        sourceCode: String,
        onProgress: (String) -> Unit
    ): Model = mutex.withLock {
        val report: (String) -> Unit = { msg ->
            mainHandler.post { onProgress(msg) }
        }
        withContext(Dispatchers.IO) {
            val spec = specs[sourceCode.lowercase()] ?: specs.getValue("en")
            val root = File(context.filesDir, "vosk_models").apply { mkdirs() }
            val targetDir = File(root, spec.folder)
            val marker = File(targetDir, ".ready")

            val cached = cachedModel
            if (cached != null && cachedFolder == spec.folder && marker.exists()) {
                return@withContext cached
            }

            if (!marker.exists()) {
                installModel(context, spec, root, targetDir, report)
            }

            report("جاري تشغيل محرك الصوت…")
            try {
                cachedModel?.close()
            } catch (_: Throwable) {
            }
            cachedModel = null
            cachedFolder = null

            val model = try {
                Model(targetDir.absolutePath)
            } catch (e: Throwable) {
                targetDir.deleteRecursively()
                throw e
            }
            cachedModel = model
            cachedFolder = spec.folder
            model
        }
    }

    private fun installModel(
        context: Context,
        spec: Spec,
        root: File,
        targetDir: File,
        report: (String) -> Unit
    ) {
        val zipTmp = File(root, spec.folder + ".downloading")
        val extractTmp = File(root, spec.folder + "_extracting")
        extractTmp.deleteRecursively()
        extractTmp.mkdirs()

        val bundled: InputStream? = try {
            context.assets.open(spec.folder + ".zip")
        } catch (_: IOException) {
            null
        }

        if (bundled != null) {
            report("جاري تجهيز حزمة الصوت المدمجة (مرة واحدة)…")
            extractZip(bundled, spec.folder, extractTmp)
        } else {
            report("جاري تحميل حزمة الصوت (مرة واحدة)…")
            downloadWithProgress(spec.url, zipTmp) { pct ->
                report("تحميل حزمة الصوت: $pct%")
            }
            report("جاري فك ضغط حزمة الصوت…")
            extractZip(zipTmp.inputStream(), spec.folder, extractTmp)
        }

        if (extractTmp.walkTopDown().none { it.name == "final.mdl" }) {
            throw IOException("Voice model is incomplete")
        }
        File(extractTmp, ".ready").createNewFile()
        targetDir.deleteRecursively()
        if (!extractTmp.renameTo(targetDir)) {
            throw IOException("Failed to finalize model folder")
        }
        zipTmp.delete()
    }

    private fun downloadWithProgress(urlStr: String, dest: File, onProgress: (Int) -> Unit) {
        val conn = URL(urlStr).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 20000
            conn.readTimeout = 60000
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", "LiveTranslate-App/1.1")
            if (conn.responseCode !in 200..299) {
                throw IOException("HTTP ${conn.responseCode}")
            }
            val total = conn.contentLengthLong
            var downloaded = 0L
            var lastPct = -1
            conn.inputStream.use { input ->
                FileOutputStream(dest).use { out ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        downloaded += n
                        if (total > 0) {
                            val pct = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                            if (pct != lastPct) {
                                lastPct = pct
                                onProgress(pct)
                            }
                        }
                    }
                }
            }
            if (total > 0 && downloaded != total) {
                throw IOException("Download incomplete")
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun extractZip(source: InputStream, folderName: String, outDir: File) {
        val prefix = "$folderName/"
        val baseCanon = outDir.canonicalPath + File.separator
        ZipInputStream(source.buffered()).use { zin ->
            while (true) {
                val entry = zin.nextEntry ?: break
                val name = entry.name.removePrefix(prefix)
                if (name.isBlank()) continue
                val outFile = File(outDir, name)
                if (!outFile.canonicalPath.startsWith(baseCanon)) continue
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    FileOutputStream(outFile).use { out -> zin.copyTo(out, 32 * 1024) }
                }
            }
        }
    }
}
