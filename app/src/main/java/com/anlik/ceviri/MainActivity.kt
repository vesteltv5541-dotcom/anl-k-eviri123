package com.anlik.ceviri

import android.Manifest
import android.content.Intent
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts

class MainActivity : ComponentActivity() {
    private val ayar by lazy { getSharedPreferences("ayar", MODE_PRIVATE) }
    private lateinit var durum: TextView

    private val ekranIzni = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == RESULT_OK && r.data != null) {
            startForegroundService(Intent(this, CeviriService::class.java)
                .setAction(CeviriService.BASLAT).putExtra("kod", r.resultCode).putExtra("veri", r.data))
            moveTaskToBack(true)
        } else Toast.makeText(this, "Ekran kaydı izni verilmedi", Toast.LENGTH_SHORT).show()
    }
    private val bildirimIzni = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ekranIste() }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val d = resources.displayMetrics.density
        val kok = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding((20 * d).toInt(), (40 * d).toInt(), (20 * d).toInt(), (20 * d).toInt()) }
        fun yazi(t: String, boy: Float = 15f) = TextView(this).apply { text = t; textSize = boy; setPadding(0, (10 * d).toInt(), 0, 0) }.also { kok.addView(it) }
        fun dugme(t: String, f: () -> Unit) = Button(this).apply { text = t; setOnClickListener { f() } }.also { kok.addView(it) }

        yazi("Anlık Çeviri", 24f)
        durum = yazi("")
        dugme("1) Diğer uygulamaların üstünde gösterme izni") {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }
        dugme("2) Çeviriyi başlat") { baslat() }
        dugme("Durdur") { startService(Intent(this, CeviriService::class.java).setAction(CeviriService.DURDUR)) ; guncelle() }

        Switch(this).apply {
            text = "Panel modu (titremesiz: çeviriler tek şeritte listelenir)"
            isChecked = ayar.getBoolean("panel", false)
            setOnCheckedChangeListener { _, v -> ayar.edit().putBoolean("panel", v).apply() }
        }.also { kok.addView(it) }
        Switch(this).apply {
            text = "Paneli ekranın altına koy"
            isChecked = ayar.getBoolean("altta", false)
            setOnCheckedChangeListener { _, v -> ayar.edit().putBoolean("altta", v).apply() }
        }.also { kok.addView(it) }

        val boyYazi = yazi("")
        fun boyGoster(v: Int) { boyYazi.text = "Yazı boyutu: %$v" }
        boyGoster(ayar.getInt("olcek", 100))
        seek(kok, 50, 200, ayar.getInt("olcek", 100)) { ayar.edit().putInt("olcek", it).apply(); boyGoster(it) }

        anahtar(kok, "Ekrana dokununca çevirileri yenile (hikâye oyunları için)", "dokunma", true)
        anahtar(kok, "Ekran belirgin değişince alttaki yazıyı kontrol et", "degisim", true)

        val otoYazi = yazi("")
        fun otoGoster(v: Int) { otoYazi.text = if (v < 300) "Düzenli kontrol: KAPALI (çeviri, yazı değişene ya da dokunana kadar sabit kalır)" else "Düzenli kontrol: her ${v} ms (kısa bir kırpışma olur)" }
        otoGoster(ayar.getInt("oto", 0))
        seek(kok, 0, 5000, ayar.getInt("oto", 0)) { val v = if (it < 300) 0 else it; ayar.edit().putInt("oto", v).apply(); otoGoster(v) }

        yazi("İpucu: Bildirimdeki \"Kapat/Aç\" düğmesiyle çeviriyi oyundan çıkmadan durdurabilirsiniz.", 13f).setTextColor(Color.GRAY)
        setContentView(ScrollView(this).apply { addView(kok) })
    }

    private fun anahtar(kok: LinearLayout, t: String, k: String, vars: Boolean) {
        kok.addView(Switch(this).apply {
            text = t; isChecked = ayar.getBoolean(k, vars)
            setOnCheckedChangeListener { _, v -> ayar.edit().putBoolean(k, v).apply() }
        })
    }

    private fun seek(kok: LinearLayout, min: Int, max: Int, deger: Int, f: (Int) -> Unit) {
        kok.addView(SeekBar(this).apply {
            this.max = max - min; progress = deger - min
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, u: Boolean) { if (u) f(p + min) }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        })
    }

    override fun onResume() { super.onResume(); guncelle() }

    private fun guncelle() {
        durum.text = buildString {
            append(if (Settings.canDrawOverlays(this@MainActivity)) "✔ Üstte gösterme izni var\n" else "✘ Üstte gösterme izni YOK (1. düğme)\n")
            append(if (CeviriService.calisiyor) "● Çeviri çalışıyor" else "○ Çeviri kapalı")
        }
    }

    private fun baslat() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Önce 1. düğmeden izni verin", Toast.LENGTH_LONG).show(); return
        }
        if (Build.VERSION.SDK_INT >= 33) bildirimIzni.launch(Manifest.permission.POST_NOTIFICATIONS) else ekranIste()
    }

    private fun ekranIste() {
        ekranIzni.launch(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent())
    }
}
