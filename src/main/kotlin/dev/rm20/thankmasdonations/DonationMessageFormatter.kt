package dev.rm20.thankmasdonations

import com.hypixel.hytale.server.core.Message
import java.util.Locale

data class DonationTier(
    val threshold: Double,
    val color: String,
    val bold: Boolean
)

data class DonationMessageParts(
    val prefixBracketColor: String,
    val prefixTextColor: String,
    val donorName: String,
    val formattedAmount: String,
    val tier: DonationTier
) {
    val plainText: String
        get() = "[Donations] $donorName donated $formattedAmount"
}

object DonationMessageFormatter {

    const val PREFIX_BRACKET_COLOR = "#FF5555"
    const val PREFIX_TEXT_COLOR = "#55FF55"
    const val DEFAULT_COLOR = "#E0E0E0"
    const val TIER_1_COLOR = "#55FF55"
    const val TIER_10_COLOR = "#55FFFF"
    const val TIER_50_COLOR = "#FFAA00"
    const val TIER_100_COLOR = "#FF5555"
    const val TIER_1000_COLOR = "#FF55FF"
    const val TIER_5000_COLOR = "#FFD700"

    fun resolveTier(amount: Double): DonationTier = when {
        amount >= 5000.0 -> DonationTier(5000.0, TIER_5000_COLOR, bold = true)
        amount >= 1000.0 -> DonationTier(1000.0, TIER_1000_COLOR, bold = true)
        amount >= 100.0 -> DonationTier(100.0, TIER_100_COLOR, bold = false)
        amount >= 50.0 -> DonationTier(50.0, TIER_50_COLOR, bold = false)
        amount >= 10.0 -> DonationTier(10.0, TIER_10_COLOR, bold = false)
        amount >= 1.0 -> DonationTier(1.0, TIER_1_COLOR, bold = false)
        else -> DonationTier(0.0, DEFAULT_COLOR, bold = false)
    }

    fun formatAmount(amount: Double, currency: String?): String {
        val code = currency?.trim()?.uppercase(Locale.ROOT).orEmpty().ifEmpty { "USD" }
        val formattedNumber = String.format(Locale.US, "%.2f", amount)
        return when (code) {
            "USD" -> "$$formattedNumber"
            "GBP" -> "\u00A3$formattedNumber"
            "EUR" -> "\u20AC$formattedNumber"
            "CAD" -> "CA$$formattedNumber"
            "AUD" -> "A$$formattedNumber"
            else -> "$formattedNumber $code"
        }
    }

    fun buildParts(
        donorName: String?,
        amount: Double,
        currency: String?
    ): DonationMessageParts {
        val safeName = donorName?.trim()?.ifEmpty { "Anonymous" } ?: "Anonymous"
        val formattedAmount = formatAmount(amount, currency)
        val tier = resolveTier(amount)
        return DonationMessageParts(
            prefixBracketColor = PREFIX_BRACKET_COLOR,
            prefixTextColor = PREFIX_TEXT_COLOR,
            donorName = safeName,
            formattedAmount = formattedAmount,
            tier = tier
        )
    }

    fun format(
        donorName: String?,
        amount: Double,
        currency: String?
    ): Message {
        val parts = buildParts(donorName, amount, currency)
        return Message.join(
            Message.raw("[").color(parts.prefixBracketColor),
            Message.raw("Donations").color(parts.prefixTextColor).bold(true),
            Message.raw("] ").color(parts.prefixBracketColor),
            Message.raw(parts.donorName).color(parts.tier.color).bold(true),
            Message.raw(" donated ").color("#FFF8E7").bold(parts.tier.bold),
            Message.raw(parts.formattedAmount).color(parts.tier.color).bold(true)
        )
    }
}
