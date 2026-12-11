package com.anlik.ceviri

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.TypedValue
import android.view.View
import kotlin.math.max

/** Ekranın üstüne çizilen, dokunmaları geçiren şeffaf katman. Koordinatlar = ekran pikselleri. */
class Katman(ctx: Context) : View(ctx) {
    class Kutu(val r: RectF, val lh: Float, val metin: String)

    @Volatile private var liste: List<Kutu> = emptyList()
    /** Son çizilen kutular (ekran koordinatı). Servis, ekran değişim kontrolünde bunları yok sayar. */
    @Volatile var cizilen: List<RectF> = emptyList(); private set
    var panelModu = false
    var panelAltta = false
    var olcek = 1f

    private val arka = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(235, 0, 0, 0) }
    private val tp = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val konum = IntArray(2)

    fun ayarla(l: List<Kutu>) { liste = l; if (l.isEmpty()) cizilen = emptyList(); invalidate() }
    fun bosMu() = liste.isEmpty()

    private fun px(sp: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, resources.displayMetrics)
    private fun duzen(t: String, w: Float, hiza: Layout.Alignment) =
        StaticLayout.Builder.obtain(t, 0, t.length, tp, max(1, w.toInt()))
            .setAlignment(hiza).setIncludePad(false).build()

    override fun onDraw(c: Canvas) {
        val l = liste
        if (l.isEmpty()) return
        getLocationOnScreen(konum)
        c.save(); c.translate(-konum[0].toFloat(), -konum[1].toFloat())
        val ekranG = width + konum[0].toFloat()
        val ekranY = height + konum[1].toFloat()
        val yeni = ArrayList<RectF>()
        if (panelModu) panel(c, l, ekranG, ekranY, yeni) else l.forEach { kutu(c, it, ekranG, ekranY, yeni) }
        cizilen = yeni
        c.restore()
    }

    private fun kutu(c: Canvas, k: Kutu, eg: Float, ey: Float, out: MutableList<RectF>) {
        val pad = max(4f, k.lh * 0.25f)
        val enAz = px(10f)
        var fs = (k.lh * 0.8f * olcek).coerceIn(px(11f), px(40f))
        val gen = max(k.r.width(), px(70f)).coerceAtMost(eg - 2 * pad)
        tp.textSize = fs
        var d = duzen(k.metin, gen, Layout.Alignment.ALIGN_CENTER)
        // Türkçe genelde uzun: sığana kadar küçült (en az okunabilir boyuta kadar)
        while (d.height > k.r.height() * 1.2f && fs > enAz) {
            fs *= 0.9f; tp.textSize = fs; d = duzen(k.metin, gen, Layout.Alignment.ALIGN_CENTER)
        }
        val bw = gen + 2 * pad
        val bh = max(d.height.toFloat(), k.r.height()) + 2 * pad
        val sol = (k.r.centerX() - bw / 2).coerceIn(0f, max(0f, eg - bw))
        val ust = (k.r.centerY() - bh / 2).coerceIn(0f, max(0f, ey - bh))
        val rr = RectF(sol, ust, sol + bw, ust + bh)
        c.drawRoundRect(rr, pad, pad, arka)
        c.save(); c.translate(sol + pad, ust + (bh - d.height) / 2); d.draw(c); c.restore()
        out += rr
    }

    /** Titremesiz mod: tüm çeviriler ekranın üstünde/altında tek bir şeritte listelenir. */
    private fun panel(c: Canvas, l: List<Kutu>, eg: Float, ey: Float, out: MutableList<RectF>) {
        val pad = px(10f)
        tp.textSize = px(16f) * olcek
        val metin = l.sortedBy { it.r.top }.joinToString("\n") { it.metin }
        val gen = eg - 4 * pad
        var d = duzen(metin, gen, Layout.Alignment.ALIGN_NORMAL)
        val enFazla = ey * 0.4f
        while (d.height > enFazla && tp.textSize > px(11f)) { tp.textSize *= 0.9f; d = duzen(metin, gen, Layout.Alignment.ALIGN_NORMAL) }
        val bh = d.height.coerceAtMost(enFazla.toInt()) + 2 * pad
        val ust = if (panelAltta) ey - bh - px(48f) else px(32f)
        val rr = RectF(pad, ust, eg - pad, ust + bh)
        c.drawRoundRect(rr, pad, pad, arka)
        c.save(); c.clipRect(rr); c.translate(2 * pad, ust + pad); d.draw(c); c.restore()
        out += rr
    }
}
