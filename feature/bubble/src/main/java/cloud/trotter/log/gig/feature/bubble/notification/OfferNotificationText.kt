package cloud.trotter.log.gig.feature.bubble.notification

import kotlin.math.roundToInt
import android.graphics.Typeface
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.style.AbsoluteSizeSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import androidx.compose.ui.graphics.toArgb
import cloud.trotter.log.gig.core.designsystem.text.EMPTY_VALUE
import cloud.trotter.log.gig.core.designsystem.theme.AppColors
import cloud.trotter.log.gig.domain.format.Formats
import cloud.trotter.log.gig.feature.bubble.hud.GaugeTone

/**
 * The offer pop-up's three custom views, each with Android's content height cap in dp (Android 12+ under
 * DecoratedCustomViewStyle) and the font scale its text stops growing at. The collapsed row in the shade carries no
 * actions: the dasher expands it, or uses the heads-up, to accept or decline.
 */
enum class OfferPopUpView(val capDp: Int, val maxScale: Float) {
    COLLAPSED(48, 1.6f),
    HEADS_UP(88, 1.2f),
    EXPANDED(252, 1.1f),
}

/**
 * The offer pop-up's text sizes in sp. Each layout spends its [OfferPopUpView.capDp] exactly at 100 %, so each row's
 * minHeight must hold its tallest text at the view's [OfferPopUpView.maxScale] ([LINE_EM] per sp, the text views set
 * `includeFontPadding="false"`). Accept and Decline keep the system scale: their 48 dp holds 15 sp to 200 %.
 */
object OfferPopUpText {
    /** Line height per sp of the default typeface without font padding, rounded up from Roboto's 1.17. */
    const val LINE_EM = 1.2f

    const val HERO_COMPACT = 24
    const val HERO_UNIT_COMPACT = 15
    const val HERO_EXPANDED = 44
    const val HERO_UNIT_EXPANDED = 24
    const val FIGURE = 14
    const val FIGURE_LABEL = 10
    const val RATE = 18
    const val RATE_UNIT = 12
    const val NOTE = 12
    const val COUNTDOWN_COMPACT = 18
    const val COUNTDOWN_EXPANDED = 20
    const val STORE = 18
    const val LEFT = 13
    const val ADD_ON = 15

    fun scale(fontScale: Float, view: OfferPopUpView): Float = fontScale.coerceAtMost(view.maxScale)
}

/** Android spans keep the same money parts as OfferHero, including the sign and currency symbol. */
fun offerNotificationHero(pay: Double?, expanded: Boolean, colors: AppColors, scaledDensity: Float = 1f): CharSequence {
    val wholeSize = if (expanded) OfferPopUpText.HERO_EXPANDED else OfferPopUpText.HERO_COMPACT
    val unitSize = if (expanded) OfferPopUpText.HERO_UNIT_EXPANDED else OfferPopUpText.HERO_UNIT_COMPACT
    val parts = pay?.let(Formats::moneyParts)
    return SpannableStringBuilder().apply {
        if (parts == null) segment(EMPTY_VALUE, wholeSize, colors.text.toArgb(), true, scaledDensity)
        else {
            segment(parts.sign + parts.symbol, unitSize, colors.text2.toArgb(), true, scaledDensity)
            segment(parts.whole, wholeSize, colors.text.toArgb(), true, scaledDensity)
            segment(parts.fraction, unitSize, colors.text2.toArgb(), true, scaledDensity)
        }
    }
}

fun offerNotificationRate(rate: RateText, colors: AppColors, scaledDensity: Float = 1f): CharSequence {
    val ink = when (rate.tone) {
        GaugeTone.GOOD -> colors.good
        GaugeTone.WARN -> colors.warn
        GaugeTone.NEUTRAL -> colors.text
    }
    return offerNotificationFigure(rate.value, rate.unit, OfferPopUpText.RATE, OfferPopUpText.RATE_UNIT, ink.toArgb(),
        colors.neutral.toArgb(), scaledDensity)
}

fun offerNotificationFigure(value: String, label: String, valueSp: Int, labelSp: Int,
    valueArgb: Int, labelArgb: Int = valueArgb, scaledDensity: Float = 1f): CharSequence = SpannableStringBuilder().apply {
    segment(value, valueSp, valueArgb, true, scaledDensity)
    segment(label, labelSp, labelArgb, false, scaledDensity)
}

private fun SpannableStringBuilder.segment(value: String, size: Int, ink: Int, bold: Boolean, scaledDensity: Float) {
    val start = length
    append(value)
    if (length == start) return
    setSpan(AbsoluteSizeSpan((size * scaledDensity).roundToInt()), start, length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
    setSpan(ForegroundColorSpan(ink), start, length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
    setSpan(StyleSpan(if (bold) Typeface.BOLD else Typeface.NORMAL), start, length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
}
