package com.anlik.ceviri

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Icon
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.hardware.input.InputManager
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max

/**
 * Arka planda çalışan servis: ekranı yakalar (MediaProjection), ML Kit ile yazıyı okur,
 * Türkçeye çevirir ve dokunmaları geçiren katmanla yazının üstüne koyar.
 */
class CeviriService : Service() {
    companion object {
        const val BASLAT = "baslat"; const val ACKAPA = "ackapa"; const val DURDUR = "durdur"
        private const val KANAL = "ceviri"
        private const val MIN_ARA = 200L     // iki OCR arası en kısa süre (ms)
        private const val STABIL = 350L      // yazı bu kadar sabit kalmadan internete sorulmaz (daktilo efekti)
        private const val KW = 120           // değişim kontrolü için küçük görüntü genişliği
        @Volatile var calisiyor = false
    }

    private val tekIs = Executors.newSingleThreadExecutor()
    private val tek = tekIs.asCoroutineDispatcher()
    private val kapsam = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val ocr = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private lateinit var cev: Cevirmen
    private lateinit var wm: WindowManager
    private lateinit var ayar: SharedPreferences
    private val ayarDinle = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> ayarUygula() }

    private var mp: MediaProjection? = null
    private var vd: VirtualDisplay? = null
    private var okuyucu: ImageReader? = null
    private var katman: Katman? = null
    private var dokunmaGozcu: View? = null
    private var ekW = 0; private var ekH = 0

    @Volatile private var acik = true
    @Volatile private var zorla = true
    @Volatile private var otoAralik = 0L            // 0 = kapalı
    @Volatile private var degisimdeBak = true
    @Volatile private var dokununcaYenile = true
    @Volatile private var dokunmaBekle = 0L

    /** Ekrana yerleşmiş ("emin olunmuş") çeviri. imza: yazının altındaki görüntünün parmak izi. */
    private class Sabit(val r: RectF, val lh: Float, val anahtar: String, val ceviri: String, val imza: IntArray)
    private class Bekleyen(val b: Blok, val t: String, val buyuk: Boolean, val imza: IntArray)

    private val sabitler = ArrayList<Sabit>()
    private val bekleyen = HashMap<String, Bekleyen>()
    private var tampon: Bitmap? = null
    private var tamponTemiz = false
    private var oncekiKucuk: IntArray? = null
    private var oncekiMaske: List<RectF> = emptyList()
    private var degisim = 0L; private var sonKareZaman = 0L; private var sonOcr = 0L
    private var tekrar = 0L                          // planlanmış yeniden kontrol zamanı (0 = yok)
    private var oncekiAnahtar = setOf<String>()
    private val istenen = HashSet<String>()
    private val hatali = HashMap<String, Long>()

    override fun onBind(i: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        ayar = getSharedPreferences("ayar", MODE_PRIVATE)
        cev = Cevirmen(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACKAPA -> {
                acik = !acik
                kapsam.launch(tek) { sabitler.clear(); bekleyen.clear(); oncekiAnahtar = emptySet(); goster(); zorla = true }
                bildirimGuncelle()
            }
            DURDUR -> stopSelf()
            BASLAT -> if (mp == null) baslat(intent)
        }
        if (mp == null && intent?.action != BASLAT) stopSelf()
        return START_NOT_STICKY
    }

    @Suppress("DEPRECATION")
    private fun baslat(i: Intent) {
        val veri = i.getParcelableExtra<Intent>("veri") ?: return stopSelf()
        // Android 14: ekran yakalamadan ÖNCE ön plan servisi olmak zorunlu
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, bildirim(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        else startForeground(1, bildirim())
        val p = getSystemService(MediaProjectionManager::class.java).getMediaProjection(i.getIntExtra("kod", 0), veri)
            ?: return stopSelf()
        p.registerCallback(object : MediaProjection.Callback() { override fun onStop() { stopSelf() } }, Handler(Looper.getMainLooper()))
        mp = p
        katmanKur()
        dokunmaKur()
        calisiyor = true
        ayar.registerOnSharedPreferenceChangeListener(ayarDinle)
        kapsam.launch(tek) {
            ekranKur()
            while (isActive) {
                try { if (acik) tik() } catch (e: Exception) { Log.w("ceviri", "tik", e) }
                delay(100)
            }
        }
    }

    private fun katmanKur() {
        val k = Katman(this)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT)
        lp.gravity = Gravity.TOP or Gravity.START
        if (Build.VERSION.SDK_INT >= 28)
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        // Android 12+: dokunmaların oyuna geçmesi için katman en fazla bu kadar opak olabilir
        if (Build.VERSION.SDK_INT >= 31)
            lp.alpha = getSystemService(InputManager::class.java).maximumObscuringOpacityForTouch
        wm.addView(k, lp)
        katman = k
        ayarUygula()
    }

    /** 1x1 piksellik görünmez pencere: başka uygulamadaki her dokunuşta ACTION_OUTSIDE alır.
     *  Böylece oyunda ekrana dokunduğunuzu (hikâyenin ilerlediğini) anlarız. */
    private fun dokunmaKur() {
        val v = View(this)
        v.setOnTouchListener { _, e -> if (e.action == MotionEvent.ACTION_OUTSIDE) dokunuldu(); false }
        val lp = WindowManager.LayoutParams(1, 1, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH, PixelFormat.TRANSLUCENT)
        lp.gravity = Gravity.TOP or Gravity.START
        runCatching { wm.addView(v, lp); dokunmaGozcu = v }
    }

    private fun dokunuldu() {
        if (!dokununcaYenile || !acik) return
        kapsam.launch(tek) {
            // Hikâye ilerliyor: eski çevirileri kaldır, yeni yazı oturunca okunsun.
            // Yazı değişmediyse çeviri önbellekten anında geri gelir.
            sabitler.clear(); bekleyen.clear(); oncekiAnahtar = emptySet()
            goster()
            dokunmaBekle = SystemClock.uptimeMillis() + 280
            zorla = true
        }
    }

    private fun ayarUygula() {
        otoAralik = ayar.getInt("oto", 0).toLong()
        degisimdeBak = ayar.getBoolean("degisim", true)
        dokununcaYenile = ayar.getBoolean("dokunma", true)
        katman?.post {
            katman?.apply {
                olcek = ayar.getInt("olcek", 100) / 100f
                panelModu = ayar.getBoolean("panel", false)
                panelAltta = ayar.getBoolean("altta", false)
                invalidate()
            }
        }
        zorla = true
    }

    /** Ekran boyutu değiştiyse (döndürme) yakalama yüzeyini yeniden boyutlandırır. */
    private fun ekranKur() {
        val m = DisplayMetrics()
        @Suppress("DEPRECATION")
        getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(m)
        if (m.widthPixels == ekW && m.heightPixels == ekH && vd != null) return
        ekW = m.widthPixels; ekH = m.heightPixels
        val eski = okuyucu
        val yeni = ImageReader.newInstance(ekW, ekH, PixelFormat.RGBA_8888, 2)
        okuyucu = yeni
        val v = vd
        if (v == null) vd = mp?.createVirtualDisplay("ceviri", ekW, ekH, m.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, yeni.surface, null, null)
        else { v.resize(ekW, ekH, m.densityDpi); v.surface = yeni.surface }
        eski?.close()
        tampon = null; oncekiKucuk = null; zorla = true
    }

    override fun onConfigurationChanged(c: Configuration) {
        super.onConfigurationChanged(c)
        kapsam.launch(tek) { sabitler.clear(); bekleyen.clear(); goster(); ekranKur() }
    }

    /** En yeni kareyi alır; ekranda hiçbir şey değişmediyse null döner (Android yeni kare üretmez). */
    private fun kareAl(): Bitmap? {
        val img = okuyucu?.acquireLatestImage() ?: return null
        try {
            val p = img.planes[0]
            val bw = p.rowStride / p.pixelStride
            var b = tampon
            if (b == null || b.width != bw || b.height != img.height) {
                b = Bitmap.createBitmap(bw, img.height, Bitmap.Config.ARGB_8888); tampon = b
            }
            p.buffer.rewind(); b.copyPixelsFromBuffer(p.buffer)
            tamponTemiz = katman?.cizilen.isNullOrEmpty()
            return b
        } finally { img.close() }
    }

    private fun gri(c: Int) = (Color.red(c) * 3 + Color.green(c) * 6 + Color.blue(c)) / 10

    private fun kucuk(b: Bitmap): IntArray {
        val kh = max(1, KW * b.height / b.width)
        val s = Bitmap.createScaledBitmap(b, KW, kh, true)
        val px = IntArray(KW * kh); s.getPixels(px, 0, KW, 0, 0, KW, kh); s.recycle()
        for (i in px.indices) px[i] = gri(px[i])
        return px
    }

    /** Kendi kutularımızın dışında kaç küçük-piksel değişti. */
    private fun degisenSayisi(a: IntArray?, b: IntArray, olc: Float, maske: List<RectF>): Int {
        if (a == null || a.size != b.size) return Int.MAX_VALUE
        var n = 0
        for (i in b.indices) {
            if (abs(a[i] - b[i]) <= 12) continue
            val x = (i % KW) / olc; val y = (i / KW) / olc
            if (maske.any { it.left - 10 <= x && x <= it.right + 10 && it.top - 10 <= y && y <= it.bottom + 10 }) continue
            n++
        }
        return n
    }

    /** Bir yazı alanının 24x8 gri parmak izi: yazı değiştiyse bu da değişir. */
    private fun imza(b: Bitmap, r: RectF): IntArray {
        val out = IntArray(24 * 8)
        val w = max(1f, r.width()); val h = max(1f, r.height())
        for (gy in 0 until 8) for (gx in 0 until 24) {
            val x = (r.left + (gx + 0.5f) * w / 24).toInt().coerceIn(0, b.width - 1)
            val y = (r.top + (gy + 0.5f) * h / 8).toInt().coerceIn(0, b.height - 1)
            out[gy * 24 + gx] = gri(b.getPixel(x, y))
        }
        return out
    }

    private fun imzaFarki(a: IntArray, b: IntArray): Float {
        var t = 0; for (i in a.indices) t += abs(a[i] - b[i]); return t.toFloat() / a.size
    }

    private fun kesisir(a: RectF, b: RectF): Boolean {
        val g = (minOf(a.right, b.right) - maxOf(a.left, b.left)).coerceAtLeast(0f)
        val y = (minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)).coerceAtLeast(0f)
        val kucukAlan = minOf(a.width() * a.height(), b.width() * b.height()).coerceAtLeast(1f)
        return g * y / kucukAlan > 0.3f
    }

    /** OCR bazen bir harfi farklı okur; %85+ benzer metinler "aynı yazı" sayılır (gereksiz yenileme olmaz). */
    private fun benzer(a: String, b: String): Boolean {
        if (a == b) return true
        val n = a.length; val m = b.length
        if (n == 0 || m == 0 || abs(n - m) > max(n, m) * 0.15f) return false
        var onc = IntArray(m + 1) { it }; var su = IntArray(m + 1)
        for (i in 1..n) {
            su[0] = i
            for (j in 1..m) su[j] = minOf(onc[j] + 1, su[j - 1] + 1, onc[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            val t = onc; onc = su; su = t
        }
        return onc[m] <= max(n, m) * 0.15f
    }

    private suspend fun tik() {
        val k = katman ?: return
        val simdi = SystemClock.uptimeMillis()
        val kare = kareAl()
        if (simdi < dokunmaBekle) return
        // Üstüne yaz modunda kutular yazıyı örter: altına bakmak için onları bir an gizlemek gerekir.
        val gizlemeli = !k.panelModu && !k.bosMu()
        if (kare != null) {
            sonKareZaman = simdi
            val kk = kucuk(kare)
            val maske = k.cizilen
            val n = degisenSayisi(oncekiKucuk, kk, KW.toFloat() / kare.width, maske + oncekiMaske)
            // Kutular ekrandayken yalnızca belirgin değişimler sayılır (küçük animasyonlar kırpıştırmasın)
            val esik = if (gizlemeli) max(8, kk.size / 150) else max(3, kk.size / 2500)
            if (n >= esik) degisim = simdi
            oncekiKucuk = kk; oncekiMaske = maske
        }
        val gecen = simdi - sonOcr
        val gerek = zorla || (tekrar in 1..simdi) ||
            (if (gizlemeli)
                (degisimdeBak && degisim > sonOcr && gecen >= 900) ||
                    (otoAralik > 0 && sonKareZaman > sonOcr && gecen >= otoAralik)
             else degisim > sonOcr && gecen >= MIN_ARA)
        if (!gerek) return
        zorla = false; tekrar = 0
        val goruntu = when {
            gizlemeli -> temizKare()
            kare != null -> kare
            tamponTemiz || k.panelModu -> tampon
            else -> temizKare()
        }
        sonOcr = SystemClock.uptimeMillis()
        if (goruntu != null) kontrol(goruntu)
    }

    /** Kutuları ~2-3 kare gizleyip altındaki asıl yazıyı yakalar. */
    private suspend fun temizKare(): Bitmap? {
        val k = katman ?: return null
        withContext(Dispatchers.Main) { k.visibility = View.INVISIBLE }
        delay(55)
        var b = kareAl()
        if (b == null) { delay(35); b = kareAl() }
        withContext(Dispatchers.Main) { k.visibility = View.VISIBLE }
        return b
    }

    private suspend fun kontrol(bmp: Bitmap) {
        var degisti = false   // bir çeviri kaldırıldı mı (yazı değişiyor olabilir → kısa süre sonra tekrar bak)
        // 1) Yerleşmiş çeviriler: altındaki yazı değiştiyse kaldır, değişmediyse OCR ne derse desin KALIR.
        val iter = sabitler.iterator()
        while (iter.hasNext()) {
            val s = iter.next()
            if (imzaFarki(s.imza, imza(bmp, s.r)) > 18f) { iter.remove(); degisti = true }
        }

        // 2) Yazıyı oku
        val sonuc = ocr.process(InputImage.fromBitmap(bmp, 0)).await()
        val panel = katman?.takeIf { it.panelModu }?.cizilen.orEmpty()
        val satirlar = ArrayList<Blok>()
        for (bl in sonuc.textBlocks) for (ln in bl.lines) {
            val r = ln.boundingBox ?: continue
            if (r.height() < 8 || (ekW > 0 && r.left >= ekW)) continue
            if (panel.any { p -> p.contains(r.exactCenterX(), r.exactCenterY()) }) continue
            satirlar += Blok(ln.text, RectF(r), r.height().toFloat())
        }
        val simdi = SystemClock.uptimeMillis()
        val anahtarlar = HashSet<String>()
        val eksik = ArrayList<String>()
        var kararsiz = false
        for (b in Metin.dikeyBirlestir(satirlar)) {
            val t = Metin.hazirla(b.text)
            if (!Metin.cevrilmeli(t)) continue
            val a = Metin.anahtar(t)
            if (!anahtarlar.add(a)) continue
            val ust = sabitler.firstOrNull { kesisir(it.r, b.r) }
            if (ust != null) {
                if (benzer(ust.anahtar, a)) continue          // aynı yazı: dokunma, olduğu gibi kalsın
                sabitler.remove(ust); degisti = true          // aynı yerde başka yazı var: değiştir
            }
            val buyuk = Metin.buyukMu(b.text)
            val hazir = cev.hazir(t)
            when {
                hazir != null -> sabitler += Sabit(b.r, b.lh, a, duzelt(hazir, buyuk), imza(bmp, b.r))
                a in oncekiAnahtar -> {                       // iki okumada da aynı: yazı oturdu, çevir
                    bekleyen[a] = Bekleyen(b, t, buyuk, imza(bmp, b.r))
                    if (a !in istenen && simdi - (hatali[a] ?: 0L) >= 6000) { eksik += t; istenen += a }
                }
                else -> kararsiz = true                       // yeni/yazılmakta olan yazı: biraz bekle
            }
        }
        oncekiAnahtar = anahtarlar
        bekleyen.keys.retainAll(anahtarlar)
        if (kararsiz || degisti) tekrar = SystemClock.uptimeMillis() + STABIL
        goster()

        if (eksik.isNotEmpty()) kapsam.launch(Dispatchers.IO) {
            val r = cev.cevir(eksik)
            withContext(tek) {
                val t = SystemClock.uptimeMillis()
                eksik.forEachIndexed { i, s ->
                    val a = Metin.anahtar(s); istenen -= a
                    val c = r[i]
                    if (c == null) { hatali[a] = t; return@forEachIndexed }
                    val bk = bekleyen.remove(a) ?: return@forEachIndexed
                    sabitler.removeAll { kesisir(it.r, bk.b.r) }
                    sabitler += Sabit(bk.b.r, bk.b.lh, a, duzelt(c, bk.buyuk), bk.imza)
                }
                goster()   // çeviri gelir gelmez ekrana
            }
        }
    }

    private fun duzelt(c: String, buyuk: Boolean) = if (buyuk) Metin.trBuyuk(c) else c

    private fun goster() {
        val l = if (!acik) emptyList() else sabitler.map { Katman.Kutu(it.r, it.lh, it.ceviri) }
        katman?.post { katman?.ayarla(l) }
    }

    private fun bildirim(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(KANAL, "Anlık çeviri", NotificationManager.IMPORTANCE_LOW))
        fun pi(a: String, n: Int) = PendingIntent.getService(this, n, Intent(this, CeviriService::class.java).setAction(a),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, KANAL)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle(if (acik) "Çeviri açık" else "Çeviri duraklatıldı")
            .setContentText("İngilizce → Türkçe")
            .setOngoing(true)
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .addAction(Notification.Action.Builder(null as Icon?, if (acik) "Kapat" else "Aç", pi(ACKAPA, 1)).build())
            .addAction(Notification.Action.Builder(null as Icon?, "Durdur", pi(DURDUR, 2)).build())
            .build()
    }

    private fun bildirimGuncelle() {
        if (mp != null) getSystemService(NotificationManager::class.java).notify(1, bildirim())
    }

    override fun onDestroy() {
        calisiyor = false
        runCatching { ayar.unregisterOnSharedPreferenceChangeListener(ayarDinle) }
        kapsam.cancel()
        runCatching { vd?.release(); okuyucu?.close(); mp?.stop() }
        katman?.let { runCatching { wm.removeView(it) } }
        dokunmaGozcu?.let { runCatching { wm.removeView(it) } }
        katman = null; mp = null
        Thread { cev.kapat() }.start()
        ocr.close()
        tekIs.shutdown()
        super.onDestroy()
    }
}
