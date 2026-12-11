package com.anlik.ceviri

import android.content.Context
import android.util.Log
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Önbellek + sözlük + çeviri motorları.
 * Google ve Edge AYNI ANDA denenir, önce gelen kullanılır (en düşük gecikme).
 * İkisi de yoksa cihaz içi ML Kit modeli (internetsiz) devreye girer.
 */
class Cevirmen(ctx: Context) {
    private val UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/124.0 Mobile Safari/537.36"
    private val http = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS).readTimeout(5, TimeUnit.SECONDS).build()
    private val dosya = File(ctx.filesDir, "onbellek.json")
    private val onbellek = object : LinkedHashMap<String, String>(512, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, String>?) = size > 6000
    }
    private val ifade = HashMap<String, String>()
    private val kelime = HashMap<String, String>()
    private val koru = HashSet<String>()
    private var yeni = 0

    private val yerel = Translation.getClient(TranslatorOptions.Builder()
        .setSourceLanguage(TranslateLanguage.ENGLISH).setTargetLanguage(TranslateLanguage.TURKISH).build())
    @Volatile private var yerelHazir = false
    @Volatile private var googleBekle = 0L
    @Volatile private var edgeBekle = 0L
    @Volatile private var token: String? = null
    @Volatile private var tokenZaman = 0L

    init {
        runCatching {
            val j = JSONObject(ctx.assets.open("sozluk.json").bufferedReader().readText())
            j.optJSONObject("ifadeler")?.let { o -> o.keys().forEach { ifade[Metin.anahtar(it)] = o.getString(it) } }
            j.optJSONObject("kelimeler")?.let { o -> o.keys().forEach { kelime[Metin.anahtar(it)] = o.getString(it) } }
            j.optJSONArray("koru")?.let { a -> for (i in 0 until a.length()) koru += a.getString(i) }
        }
        runCatching {
            if (dosya.exists()) { val o = JSONObject(dosya.readText()); o.keys().forEach { onbellek[it] = o.getString(it) } }
        }
        yerel.downloadModelIfNeeded(DownloadConditions.Builder().build())
            .addOnSuccessListener { yerelHazir = true }
    }

    /** Anında bilinen çeviri (önbellek veya sözlük), yoksa null. */
    @Synchronized fun hazir(t: String): String? {
        val k = Metin.anahtar(t)
        return onbellek[k] ?: sozluk(t, k)
    }

    private fun sozluk(t: String, k: String): String? {
        ifade[k]?.let { return it }
        val tok = k.split(' ')
        val orj = Regex("[\\p{L}\\p{N}]+").findAll(t).map { it.value }.toList()
        if (tok.isEmpty() || tok.size != orj.size || tok.size > 3) return null
        return tok.indices.map { i -> kelime[tok[i]] ?: if (tok[i] in koru) orj[i] else return null }
            .joinToString(" ")
    }

    suspend fun cevir(metinler: List<String>): List<String?> {
        val sonuc = ArrayList<String?>()
        for (parca in metinler.chunked(20)) {
            var r = runCatching { cevrimici(parca) }.getOrNull()
            if (r == null && yerelHazir)
                r = parca.map { runCatching { yerel.translate(it).await() }.getOrNull() }
            sonuc += r ?: List(parca.size) { null }
        }
        synchronized(this) {
            metinler.forEachIndexed { i, t -> sonuc[i]?.let { onbellek[Metin.anahtar(t)] = it; yeni++ } }
        }
        if (yeni >= 25) kaydet()
        return sonuc
    }

    private suspend fun cevrimici(t: List<String>): List<String?>? = coroutineScope {
        val kanal = Channel<List<String?>?>(2)
        val isler = listOf(
            launch { kanal.send(runCatching { google(t) }.getOrNull()) },
            launch { kanal.send(runCatching { edge(t) }.getOrNull()) })
        var sonuc: List<String?>? = null
        for (i in 0 until 2) { val r = kanal.receive(); if (r != null) { sonuc = r; break } }
        isler.forEach { it.cancel() }
        sonuc
    }

    private fun google(t: List<String>): List<String?>? {
        if (System.currentTimeMillis() < googleBekle) return null
        val req = Request.Builder()
            .url("https://translate.googleapis.com/translate_a/single?client=gtx&sl=en&tl=tr&dt=t")
            .header("User-Agent", UA)
            .post(FormBody.Builder().add("q", t.joinToString("\n") { it.replace('\n', ' ') }).build())
            .build()
        http.newCall(req).execute().use { r ->
            if (r.code == 429 || r.code == 503) { googleBekle = System.currentTimeMillis() + 60_000; return null }
            if (!r.isSuccessful) return null
            val seg = JSONArray(r.body!!.string()).getJSONArray(0)
            val sb = StringBuilder()
            for (i in 0 until seg.length()) {
                val s = seg.optJSONArray(i) ?: continue
                if (!s.isNull(0)) sb.append(s.getString(0))
            }
            val p = sb.split("\n").map { it.trim() }
            return if (p.size == t.size) p.map { it.ifEmpty { null } } else null
        }
    }

    private fun edge(t: List<String>): List<String?>? {
        val simdi = System.currentTimeMillis()
        if (simdi < edgeBekle) return null
        if (token == null || simdi - tokenZaman > 480_000) {
            http.newCall(Request.Builder().url("https://edge.microsoft.com/translate/auth")
                .header("User-Agent", UA).build()).execute().use {
                if (!it.isSuccessful) { edgeBekle = simdi + 60_000; return null }
                token = it.body!!.string().trim(); tokenZaman = simdi
            }
        }
        val dizi = JSONArray().apply { t.forEach { put(JSONObject().put("Text", it.take(1000))) } }
        val req = Request.Builder()
            .url("https://api-edge.cognitive.microsofttranslator.com/translate?from=en&to=tr&api-version=3.0")
            .header("Authorization", "Bearer $token").header("User-Agent", UA)
            .post(dizi.toString().toRequestBody("application/json".toMediaType())).build()
        http.newCall(req).execute().use { r ->
            if (r.code == 401) { token = null; return null }
            if (r.code == 429 || r.code == 403 || r.code == 503) { edgeBekle = simdi + 60_000; return null }
            if (!r.isSuccessful) return null
            val d = JSONArray(r.body!!.string())
            if (d.length() != t.size) return null
            return (0 until d.length()).map {
                d.getJSONObject(it).optJSONArray("translations")?.optJSONObject(0)
                    ?.optString("text")?.trim()?.ifEmpty { null }
            }
        }
    }

    @Synchronized fun kaydet() {
        runCatching { dosya.writeText(JSONObject(onbellek as Map<*, *>).toString()); yeni = 0 }
            .onFailure { Log.w("ceviri", "önbellek kaydedilemedi", it) }
    }

    fun kapat() { kaydet(); yerel.close() }
}
