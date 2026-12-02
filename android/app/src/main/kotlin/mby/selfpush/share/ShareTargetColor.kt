package mby.selfpush.share

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.IconCompat
import mby.selfpush.R

enum class ShareTargetColor(val id: String, @param:StringRes val label: Int, val background: Int) {
    EMERALD("emerald", R.string.share_color_emerald, 0xFF047857.toInt()),
    BLUE("blue", R.string.share_color_blue, 0xFF1D4ED8.toInt()),
    PURPLE("purple", R.string.share_color_purple, 0xFF6D28D9.toInt()),
    PINK("pink", R.string.share_color_pink, 0xFFBE185D.toInt()),
    RED("red", R.string.share_color_red, 0xFFB91C1C.toInt()),
    ORANGE("orange", R.string.share_color_orange, 0xFFC2410C.toInt()),
    GOLD("gold", R.string.share_color_gold, 0xFF854D0E.toInt()),
    TEAL("teal", R.string.share_color_teal, 0xFF0F766E.toInt()),
    SLATE("slate", R.string.share_color_slate, 0xFF475569.toInt());

    companion object {
        fun fromId(id: String?): ShareTargetColor = entries.firstOrNull { it.id == id } ?: EMERALD
    }
}

internal fun shareTargetIcon(context: Context, color: ShareTargetColor): IconCompat {
    val size = 108
    val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    canvas.drawColor(color.background)
    val plane = requireNotNull(ContextCompat.getDrawable(context, R.drawable.ic_launcher_foreground)).mutate()
    plane.setBounds(0, 0, size, size)
    plane.draw(canvas)
    return IconCompat.createWithAdaptiveBitmap(bitmap)
}
