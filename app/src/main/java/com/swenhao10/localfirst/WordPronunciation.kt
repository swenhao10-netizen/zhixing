package com.swenhao10.localfirst

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.speech.tts.TextToSpeech
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * 单词发音（默认美式）：优先真人音频——先走有道词典美式发音直链（国内直连快），
 * 拿不到再查 Open Dictionary API（国外接口，国内网络可能连不上，只作备选），
 * 下载后缓存到 app 缓存目录，下次直接播缓存；
 * 在线都拿不到 / 没网时立刻兜底系统 TextToSpeech（Locale.US），不重试、不干等。
 * 连点只播最后一次：新点击先停掉正在播的，旧的下载结果回来也会被丢弃，不叠音。
 * 网络只用于下载发音音频，不上传任何用户数据。
 */
class WordPronouncer(
    context: Context,
    private val onTtsUnavailable: () -> Unit = {}
) {
    private val appContext = context.applicationContext
    private var player: MediaPlayer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var ttsUsable = false
    private var pendingTtsWord: String? = null
    /** 每次点击 +1；下载回来时对不上号说明已被下一次点击取代，直接丢弃。 */
    private val generation = AtomicInteger(0)

    init {
        // TTS 先备好，兜底时不用等初始化
        tts = TextToSpeech(appContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                // 没装英文语音时 setLanguage 会报缺数据/不支持，硬读只会静默没声，先验再用
                var lang = tts?.setLanguage(Locale.US) ?: TextToSpeech.LANG_NOT_SUPPORTED
                if (lang == TextToSpeech.LANG_MISSING_DATA || lang == TextToSpeech.LANG_NOT_SUPPORTED) {
                    lang = tts?.setLanguage(Locale.ENGLISH) ?: TextToSpeech.LANG_NOT_SUPPORTED
                }
                ttsUsable = lang != TextToSpeech.LANG_MISSING_DATA &&
                    lang != TextToSpeech.LANG_NOT_SUPPORTED
                ttsReady = true
                pendingTtsWord?.let { pending ->
                    pendingTtsWord = null
                    speakNow(pending)
                }
            } else {
                val hadPending = pendingTtsWord != null
                pendingTtsWord = null
                if (hadPending) onTtsUnavailable()
            }
        }
    }

    /** 播一个词的发音。查词/下载在 IO 线程，播放切回主线程。 */
    suspend fun pronounce(word: String) {
        val trimmed = word.trim()
        if (trimmed.isEmpty()) return
        val gen = generation.incrementAndGet()
        withContext(Dispatchers.Main) {
            stopPlayer()
            tts?.stop()
            pendingTtsWord = null
        }
        val audioFile = withContext(Dispatchers.IO) { cachedAudio(trimmed) ?: downloadAudio(trimmed) }
        withContext(Dispatchers.Main) {
            if (gen != generation.get()) return@withContext // 已被下一次点击取代
            if (audioFile == null || !playFile(audioFile, trimmed)) speakWithTts(trimmed)
        }
    }

    fun release() {
        generation.incrementAndGet()
        stopPlayer()
        tts?.stop()
        tts?.shutdown()
        tts = null
        ttsReady = false
        pendingTtsWord = null
    }

    // ---- 真人音频：缓存 ----

    private fun cacheDir(): File = File(appContext.cacheDir, "pronunciation").apply { mkdirs() }

    private fun cacheBaseName(word: String): String =
        word.lowercase(Locale.US).replace(Regex("[^a-z0-9]+"), "_").trim('_').ifEmpty { "word" }

    private fun cachedAudio(word: String): File? {
        val base = cacheBaseName(word)
        return cacheDir().listFiles()?.firstOrNull {
            it.isFile && it.length() > 0 &&
                it.name.substringBeforeLast('.') == base &&
                it.extension.lowercase(Locale.US) in AUDIO_EXTS
        }
    }

    /** 确定查不到音频的词记个标记，一周内直接走 TTS，不再联网干等；网络错误/限流不记，下次还能重试。 */
    private fun missMarker(word: String): File = File(cacheDir(), "${cacheBaseName(word)}.miss")

    private fun isFreshMiss(word: String): Boolean {
        val marker = missMarker(word)
        return marker.exists() && System.currentTimeMillis() - marker.lastModified() < MISS_TTL_MS
    }

    // ---- 真人音频：在线获取 ----

    /** 下载发音到缓存：先有道美式直链，失败再查 Open Dictionary；都失败返回 null，走 TTS 兜底。 */
    private fun downloadAudio(word: String): File? {
        return try {
            // 有道直链：type=2 美式。国内直连，不用先查接口再下音频，两步变一步
            val youdaoUrl = "https://dict.youdao.com/dictvoice?audio=" +
                Uri.encode(word.lowercase(Locale.US)) + "&type=2"
            var bytes = httpGet(youdaoUrl).second?.takeIf { looksLikeMp3(it) }
            var ext = "mp3"
            if (bytes == null && !isFreshMiss(word)) {
                val fetched = fetchAudioUrl(word)
                val audioUrl = fetched.url
                if (audioUrl == null) {
                    if (fetched.definitiveMiss) runCatching { missMarker(word).writeText("") }
                    return null
                }
                ext = audioUrl.substringBefore('?').substringAfterLast('.', "mp3")
                    .lowercase(Locale.US).takeIf { it in AUDIO_EXTS } ?: "mp3"
                bytes = httpGet(audioUrl).second
            }
            if (bytes == null || bytes.isEmpty()) return null
            val target = File(cacheDir(), "${cacheBaseName(word)}.$ext")
            // 临时文件名带纳秒，连点时两次下载不会写同一个文件
            val tmp = File(cacheDir(), "${cacheBaseName(word)}.${System.nanoTime()}.tmp")
            tmp.writeBytes(bytes)
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            missMarker(word).delete()
            target
        } catch (e: Exception) {
            null
        }
    }

    /** 有道查不到词时可能回非音频内容，只认 MP3 头（ID3 标签或帧同步），别把假文件缓存下来。 */
    private fun looksLikeMp3(bytes: ByteArray): Boolean {
        if (bytes.size < 500) return false
        if (bytes[0] == 'I'.code.toByte() && bytes[1] == 'D'.code.toByte() &&
            bytes[2] == '3'.code.toByte()
        ) return true
        return bytes[0] == 0xFF.toByte() && (bytes[1].toInt() and 0xE0) == 0xE0
    }

    private class FetchResult(val url: String?, val definitiveMiss: Boolean)

    private fun fetchAudioUrl(word: String): FetchResult {
        val url = "https://api.opendictionary.dev/api/v2/entries/en/" +
            Uri.encode(word.lowercase(Locale.US))
        val (code, bytes) = httpGet(url)
        // 404 是确定查不到这个词；429/5xx/没网只是这次失败，不记标记
        if (code == HttpURLConnection.HTTP_NOT_FOUND) return FetchResult(null, definitiveMiss = true)
        val body = bytes?.toString(Charsets.UTF_8)?.trim() ?: return FetchResult(null, definitiveMiss = false)
        if (!body.startsWith("[")) return FetchResult(null, definitiveMiss = false)
        val urls = mutableListOf<String>()
        try {
            val entries = JSONArray(body)
            for (i in 0 until entries.length()) {
                val phonetics = entries.optJSONObject(i)?.optJSONArray("phonetics") ?: continue
                for (j in 0 until phonetics.length()) {
                    val audio = phonetics.optJSONObject(j)?.optString("audio")?.trim().orEmpty()
                    if (audio.isNotEmpty()) urls.add(normalizeUrl(audio))
                }
            }
        } catch (e: Exception) {
            return FetchResult(null, definitiveMiss = false)
        }
        if (urls.isEmpty()) return FetchResult(null, definitiveMiss = true)
        // 美式优先：响应没有 accent 字段，靠音频文件名区分（实测美式为 En-us-*.mp3）；
        // 其次 _us / -us 等标记；都没有就用第一个
        val picked = urls.firstOrNull { "en-us" in it.lowercase(Locale.US) }
            ?: urls.firstOrNull { candidate ->
                val lower = candidate.lowercase(Locale.US)
                "_us" in lower || "-us" in lower || "/us/" in lower
            }
            ?: urls.first()
        return FetchResult(picked, definitiveMiss = false)
    }

    private fun normalizeUrl(url: String): String = when {
        url.startsWith("//") -> "https:$url"
        url.startsWith("http://") -> "https://" + url.removePrefix("http://")
        else -> url
    }

    /** 返回状态码（连不上为 -1）和响应体；非 200 时响应体为 null。 */
    private fun httpGet(url: String): Pair<Int, ByteArray?> {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 3000
                readTimeout = 4000
                // 音频直链对无 UA/异常 UA 可能回 429，带正常 UA；仍失败（429/超时）立刻走 TTS 兜底
                setRequestProperty(
                    "User-Agent",
                    "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) " +
                        "Chrome/120.0.0.0 Mobile Safari/537.36 Zhixing-Android"
                )
                setRequestProperty("Accept", "application/json, audio/*,*/*;q=0.8")
            }
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) code to null
            else code to conn.inputStream.use { it.readBytes() }
        } catch (e: Exception) {
            -1 to null
        } finally {
            conn?.disconnect()
        }
    }

    // ---- 播放 ----

    private fun playFile(file: File, word: String): Boolean {
        return try {
            stopPlayer()
            tts?.stop()
            val mp = MediaPlayer()
            player = mp
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            mp.setDataSource(file.absolutePath)
            mp.setOnCompletionListener { stopPlayer() }
            mp.setOnErrorListener { _, _, _ ->
                file.delete() // 缓存坏了就删掉，下次重新下载；这次先 TTS 兜底
                stopPlayer()
                speakWithTts(word)
                true
            }
            mp.prepare()
            mp.start()
            true
        } catch (e: Exception) {
            file.delete()
            stopPlayer()
            false
        }
    }

    private fun stopPlayer() {
        player?.let {
            try {
                it.stop()
            } catch (e: Exception) {
                // 还没开始播就停会抛，忽略，照样 release
            }
            it.release()
        }
        player = null
    }

    // ---- TTS 兜底（美式） ----

    private fun speakWithTts(word: String) {
        stopPlayer()
        if (ttsReady) speakNow(word)
        else pendingTtsWord = word // TTS 还没初始化好：记下要读的词，初始化成功后立刻读
    }

    private fun speakNow(word: String) {
        if (!ttsUsable) {
            onTtsUnavailable()
            return
        }
        val result = tts?.speak(word, TextToSpeech.QUEUE_FLUSH, null, "word-$word")
        if (result == TextToSpeech.ERROR) onTtsUnavailable()
    }

    private companion object {
        val AUDIO_EXTS = setOf("mp3", "ogg", "wav", "m4a")
        const val MISS_TTL_MS = 7L * 24 * 60 * 60 * 1000
    }
}
