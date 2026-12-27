package dev.freedive

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import androidx.core.graphics.scale
import kotlin.math.max
import kotlin.math.min

/**
 * On-demand Set-of-Mark (SoM) overlay for unlabeled or custom-canvas targets.
 * Only allocated when the user explicitly enables screenshot/vision mode;
 * free/text-only turns never invoke this helper, keeping RAM usage minimal.
 */
internal data class MarkEntry(
    val number: Int,
    val label: String,
    val path: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
)

internal class MarkedFrame(
    val bitmap: Bitmap,
    val legend: List<MarkEntry>
) : AutoCloseable {
    override fun close() {
        if (!bitmap.isRecycled) bitmap.recycle()
    }
}

internal object SetOfMark {
    const val DEFAULT_MAX_MARKS = 24
    const val DEFAULT_MAX_DIM_PX = 1080

    /**
     * Selects valid interactive targets (prioritizing unlabeled/icon targets
     * first so vision models can disambiguate them reliably).
     */
    fun selectTargets(
        screen: ControlScreen,
        frameWidth: Int,
        frameHeight: Int,
        maxMarks: Int = DEFAULT_MAX_MARKS
    ): List<ControlTarget> {
        if (frameWidth <= 0 || frameHeight <= 0 || maxMarks <= 0) return emptyList()
        return screen.targets
            .filter { target ->
                target.available && (target.clickable || target.editor || target.longClickable) &&
                    target.right > target.left && target.bottom > target.top &&
                    target.left < frameWidth && target.top < frameHeight &&
                    target.right > 0 && target.bottom > 0
            }
            .sortedBy { if (it.label.isBlank()) 0 else 1 }
            .take(maxMarks)
    }

    /**
     * Draws numbered high-contrast badges onto a memory-bounded copy of [source].
     * Caller owns the returned [MarkedFrame] and should call [MarkedFrame.close]
     * immediately after encoding to release native bitmap memory.
     */
    fun annotate(
        source: Bitmap,
        screen: ControlScreen,
        maxMarks: Int = DEFAULT_MAX_MARKS,
        maxDimPx: Int = DEFAULT_MAX_DIM_PX
    ): MarkedFrame {
        val targets = selectTargets(screen, source.width, source.height, maxMarks)
        val scale = min(1f, maxDimPx.toFloat() / max(source.width, source.height).coerceAtLeast(1))
        val targetW = (source.width * scale).toInt().coerceAtLeast(1)
        val targetH = (source.height * scale).toInt().coerceAtLeast(1)
        val scaled = if (scale < 1f) source.scale(targetW, targetH)
        else source.copy(Bitmap.Config.ARGB_8888, true)
        val canvasBitmap = if (scaled.isMutable) scaled
        else scaled.copy(Bitmap.Config.ARGB_8888, true).also { if (scaled !== source) scaled.recycle() }

        val canvas = Canvas(canvasBitmap)
        val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = max(2f, targetW / 360f)
            color = Color.argb(230, 0, 229, 170)
        }
        val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.rgb(18, 22, 34)
        }
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = max(14f, targetW / 44f)
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }
        val textBounds = Rect()
        val legend = ArrayList<MarkEntry>(targets.size)
        targets.forEachIndexed { index, target ->
            val number = index + 1
            val l = (target.left * scale).coerceIn(0f, targetW.toFloat())
            val t = (target.top * scale).coerceIn(0f, targetH.toFloat())
            val r = (target.right * scale).coerceIn(0f, targetW.toFloat())
            val b = (target.bottom * scale).coerceIn(0f, targetH.toFloat())
            canvas.drawRect(l, t, r, b, boxPaint)

            val labelText = number.toString()
            textPaint.getTextBounds(labelText, 0, labelText.length, textBounds)
            val pad = max(4f, textPaint.textSize * 0.3f)
            val halfW = textBounds.width() / 2f + pad
            val halfH = textBounds.height() / 2f + pad
            val cx = (l + halfW).coerceIn(halfW, (targetW - halfW).coerceAtLeast(halfW))
            val cy = (t + halfH).coerceIn(halfH, (targetH - halfH).coerceAtLeast(halfH))
            canvas.drawRoundRect(cx - halfW, cy - halfH, cx + halfW, cy + halfH, pad, pad, badgePaint)
            canvas.drawText(labelText, cx, cy - textBounds.exactCenterY(), textPaint)

            legend.add(
                MarkEntry(
                    number = number,
                    label = target.label.ifBlank { "(icon)" },
                    path = target.node.path,
                    left = target.left,
                    top = target.top,
                    right = target.right,
                    bottom = target.bottom
                )
            )
        }
        return MarkedFrame(canvasBitmap, legend)
    }
}
