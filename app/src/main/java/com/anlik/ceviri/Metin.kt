package com.anlik.ceviri

import android.graphics.RectF
import java.util.Locale
import kotlin.math.abs

/** OCR'dan gelen bir satır ya da birleştirilmiş paragraf. lh = tek satır yüksekliği. */
class Blok(var text: String, val r: RectF, var lh: Float, var lines: Int = 1)

/** PC sürümündeki metin işleme kurallarının Kotlin hali. */
object Metin {
    private val TR = Locale("tr")
    private val ayrac = Regex("[^\\p{L}\\p{N}]+")
    private val ATLA = setOf("esc", "tab", "enter", "shift", "ctrl", "alt", "space",
        "backspace", "caps lock", "fps", "ping", "wasd")

    /** Önbellek anahtarı: büyük/küçük harf ve noktalama farkını yok sayar. */
    fun anahtar(t: String) = ayrac.replace(t.lowercase(Locale.ROOT), " ").trim()

    fun buyukMu(t: String): Boolean {
        val h = t.filter { it.isLetter() }
        return h.length > 1 && h.all { it.isUpperCase() }
    }

    fun trBuyuk(t: String) = t.uppercase(TR)

    /** OCR hatalarını düzeltir, TAMAMI BÜYÜK metni normal cümleye çevirir (çeviri kalitesi artar). */
    fun hazirla(t0: String): String {
        var t = t0.replace('|', 'I')
        t = Regex("\\bl(?=['’](?:m|ll|ve|d|re)\\b)").replace(t, "I")
        t = Regex("\\bl\\b").replace(t, "I")
        t = Regex("\\blt\\b").replace(t, "It")
        t = Regex("(?<=[A-Za-z])0(?=[A-Za-z])").replace(t, "o")
        t = Regex("\\s+").replace(t, " ").trim()
        if (buyukMu(t) && t.count { it.isLetter() } >= 4 && t.split(' ').size >= 2) {
            t = Regex("\\bi\\b").replace(t.lowercase(Locale.ROOT), "I")
            t = t.replaceFirstChar { it.uppercase() }
        }
        return t
    }

    fun cevrilmeli(t: String): Boolean {
        val harf = t.count { it.isLetter() }
        if (harf < 3) return false
        val dolu = t.count { !it.isWhitespace() }
        if (dolu == 0 || harf.toFloat() / dolu < 0.5f) return false
        if (t.any { it in "ığşöüçİĞŞÖÜÇ" }) return false          // zaten Türkçe (kendi çevirimiz olabilir)
        val k = anahtar(t)
        return !(k in ATLA || Regex("^(fps|ping)\\b").containsMatchIn(k))
    }

    private fun listeGibi(onceki: String, sonraki: String) =
        onceki.split(' ').size <= 3 && sonraki.firstOrNull()?.isUpperCase() == true &&
            !Regex("[,;:\\-]\\s*$").containsMatchIn(onceki)

    /** Alt alta, aynı hizadaki sık satırları tek paragraf yapar (menü/listeler korunur). */
    fun dikeyBirlestir(satirlar: List<Blok>): List<Blok> {
        val bloklar = ArrayList<Blok>()
        for (it in satirlar.sortedWith(compareBy({ it.r.top }, { it.r.left }))) {
            val hedef = bloklar.firstOrNull { b ->
                val bosluk = it.r.top - b.r.bottom
                bosluk in (-0.2f * b.lh)..(0.55f * b.lh) &&
                    it.lh / b.lh in 0.6f..1.6f &&
                    (abs(it.r.left - b.r.left) <= 0.8f * b.lh || abs(it.r.centerX() - b.r.centerX()) <= 0.8f * b.lh) &&
                    !Regex("[.!?…]\\s*$").containsMatchIn(b.text) &&
                    !listeGibi(b.text, it.text)
            }
            if (hedef == null) bloklar += it else {
                hedef.lh = (hedef.lh * hedef.lines + it.lh) / (hedef.lines + 1)
                hedef.text += " " + it.text
                hedef.r.union(it.r)
                hedef.lines++
            }
        }
        return bloklar
    }
}
