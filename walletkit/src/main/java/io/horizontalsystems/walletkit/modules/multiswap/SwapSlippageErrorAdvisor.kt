package io.horizontalsystems.walletkit.modules.multiswap

import io.horizontalsystems.walletkit.R
import io.horizontalsystems.walletkit.core.ethereum.CautionViewItem
import io.horizontalsystems.walletkit.core.providers.Translator
import io.horizontalsystems.walletkit.modules.multiswap.providers.IMultiSwapProvider
import io.horizontalsystems.walletkit.modules.multiswap.sendtransaction.SlippageProbeResult
import io.horizontalsystems.walletkit.modules.multiswap.settings.SwapTransactionSlippageViewModel
import java.math.BigDecimal

/**
 * Recognizes raw EVM DEX revert errors caused by insufficient slippage tolerance or
 * fee-on-transfer tokens (e.g. `Pancake: K`, `UniswapV2: K`, `INSUFFICIENT_OUTPUT_AMOUNT`,
 * `Too little received`), prepends a plain-language explanation with a suggested slippage
 * percentage (using the live on-chain probe result when available), and preserves the
 * original revert message underneath.
 */
object SwapSlippageErrorAdvisor {

    /** Auto Slippage will never silently exceed this ceiling without explicit manual opt-in. */
    val AUTO_SLIPPAGE_MAX: BigDecimal = BigDecimal("13")

    data class Advice(
        val title: String,
        val text: String,
        val suggestedSlippage: BigDecimal?,
    )

    internal data class Strings(
        val title: String,
        val formatSuggested: (suggestedPercent: String, rawError: String) -> String,
        val formatAboveAutoCap: (requiredPercent: String, autoCapPercent: String, rawError: String) -> String,
        val formatUnswappable: (rawError: String) -> String,
        val formatMax: (rawError: String) -> String,
    )

    private val SLIPPAGE_LADDER = listOf(
        BigDecimal("3"),
        BigDecimal("5"),
        BigDecimal("8"),
        BigDecimal("12"),
        BigDecimal("15"),
        BigDecimal("20"),
        BigDecimal("25"),
        BigDecimal("30"),
        BigDecimal("40"),
        SwapTransactionSlippageViewModel.MAX_SLIPPAGE,
    )

    private val SLIPPAGE_REVERT_PATTERNS = listOf(
        // AMM invariant K failures on PancakeSwap, Uniswap V2, SushiSwap, QuickSwap, etc.
        Regex("""\b(?:pancake(?:swap)?|uniswap(?:v2)?|sushiswap|quickswap|biswap|apeswap)\s*:\s*k\b""", RegexOption.IGNORE_CASE),
        Regex("""execution\s+reverted\s*:\s*k\b""", RegexOption.IGNORE_CASE),
        // V2 routers
        Regex("""INSUFFICIENT_OUTPUT_AMOUNT""", RegexOption.IGNORE_CASE),
        // V3 / Universal Router / SmartRouter
        Regex("""Too\s+little\s+received""", RegexOption.IGNORE_CASE),
        Regex("""V[23]TooLittleReceived""", RegexOption.IGNORE_CASE),
        Regex("""MinimalOutputBalanceViolation""", RegexOption.IGNORE_CASE),
        // 1inch / aggregators / generic slippage reverts
        Regex("""Return\s+amount\s+is\s+(?:not\s+enough|less\s+than\s+minReturn)""", RegexOption.IGNORE_CASE),
        Regex("""AmountOutLessThanMin|OutputAmountTooLow|SlippageToleranceExceeded""", RegexOption.IGNORE_CASE),
    )

    fun isSlippageRevert(rawMessage: String?): Boolean {
        if (rawMessage.isNullOrBlank()) return false
        return SLIPPAGE_REVERT_PATTERNS.any { it.containsMatchIn(rawMessage) }
    }

    fun suggestSlippage(currentSlippage: BigDecimal?): BigDecimal? {
        val current = currentSlippage ?: IMultiSwapProvider.DEFAULT_SLIPPAGE
        if (current >= SwapTransactionSlippageViewModel.MAX_SLIPPAGE) return null
        return SLIPPAGE_LADDER.firstOrNull { it > current }
    }

    fun formatPercent(slippage: BigDecimal): String =
        "${slippage.stripTrailingZeros().toPlainString()}%"

    fun adviceFor(
        rawMessage: String?,
        currentSlippage: BigDecimal?,
        slippageEditable: Boolean = true,
        probeResult: SlippageProbeResult? = null,
        autoSlippageEnabled: Boolean = false,
    ): Advice? = adviceFor(
        rawMessage = rawMessage,
        currentSlippage = currentSlippage,
        slippageEditable = slippageEditable,
        probeResult = probeResult,
        autoSlippageEnabled = autoSlippageEnabled,
        strings = defaultStrings(),
    )

    internal fun adviceFor(
        rawMessage: String?,
        currentSlippage: BigDecimal?,
        slippageEditable: Boolean,
        strings: Strings,
        probeResult: SlippageProbeResult? = null,
        autoSlippageEnabled: Boolean = false,
    ): Advice? {
        if (!isSlippageRevert(rawMessage)) return null
        val cleanedRaw = rawMessage!!.trim()

        if (probeResult is SlippageProbeResult.ExceedsMaxSlippage) {
            return Advice(
                title = strings.title,
                text = strings.formatUnswappable(cleanedRaw),
                suggestedSlippage = null,
            )
        }

        if (probeResult is SlippageProbeResult.Detected && slippageEditable) {
            val recommended = probeResult.recommendedPercent
            val text = if (autoSlippageEnabled && recommended > AUTO_SLIPPAGE_MAX) {
                strings.formatAboveAutoCap(
                    formatPercent(recommended),
                    formatPercent(AUTO_SLIPPAGE_MAX),
                    cleanedRaw,
                )
            } else {
                strings.formatSuggested(formatPercent(recommended), cleanedRaw)
            }
            return Advice(
                title = strings.title,
                text = text,
                suggestedSlippage = recommended,
            )
        }

        val suggested = if (slippageEditable) suggestSlippage(currentSlippage) else null
        val text = if (suggested != null) {
            strings.formatSuggested(formatPercent(suggested), cleanedRaw)
        } else {
            strings.formatMax(cleanedRaw)
        }
        return Advice(
            title = strings.title,
            text = text,
            suggestedSlippage = suggested,
        )
    }

    fun enrichCautions(
        cautions: List<CautionViewItem>,
        currentSlippage: BigDecimal?,
        slippageEditable: Boolean = true,
        probeResult: SlippageProbeResult? = null,
        autoSlippageEnabled: Boolean = false,
    ): Pair<List<CautionViewItem>, BigDecimal?> =
        enrichCautions(
            cautions = cautions,
            currentSlippage = currentSlippage,
            slippageEditable = slippageEditable,
            strings = defaultStrings(),
            probeResult = probeResult,
            autoSlippageEnabled = autoSlippageEnabled,
        )

    internal fun enrichCautions(
        cautions: List<CautionViewItem>,
        currentSlippage: BigDecimal?,
        slippageEditable: Boolean,
        strings: Strings,
        probeResult: SlippageProbeResult? = null,
        autoSlippageEnabled: Boolean = false,
    ): Pair<List<CautionViewItem>, BigDecimal?> {
        var suggested: BigDecimal? = null
        val enriched = cautions.map { caution ->
            if (caution.type != CautionViewItem.Type.Error) {
                caution
            } else {
                val advice = adviceFor(
                    rawMessage = caution.text,
                    currentSlippage = currentSlippage,
                    slippageEditable = slippageEditable,
                    strings = strings,
                    probeResult = probeResult,
                    autoSlippageEnabled = autoSlippageEnabled,
                )
                if (advice != null) {
                    if (suggested == null) suggested = advice.suggestedSlippage
                    caution.copy(title = advice.title, text = advice.text)
                } else {
                    caution
                }
            }
        }
        return enriched to suggested
    }

    fun enrichMessage(
        rawMessage: String,
        currentSlippage: BigDecimal?,
        slippageEditable: Boolean = true,
        probeResult: SlippageProbeResult? = null,
        autoSlippageEnabled: Boolean = false,
    ): String = adviceFor(
        rawMessage = rawMessage,
        currentSlippage = currentSlippage,
        slippageEditable = slippageEditable,
        probeResult = probeResult,
        autoSlippageEnabled = autoSlippageEnabled,
    )?.text ?: rawMessage

    private fun defaultStrings() = Strings(
        title = Translator.getString(R.string.SwapError_SlippageTooLow_Title),
        formatSuggested = { suggestedPercent, rawError ->
            Translator.getString(
                R.string.SwapError_SlippageTooLow_Suggested,
                suggestedPercent,
                rawError
            )
        },
        formatAboveAutoCap = { requiredPercent, autoCapPercent, rawError ->
            Translator.getString(
                R.string.SwapError_SlippageTooLow_AboveAutoCap,
                requiredPercent,
                autoCapPercent,
                rawError
            )
        },
        formatUnswappable = { rawError ->
            Translator.getString(
                R.string.SwapError_SlippageTooLow_Unswappable,
                rawError
            )
        },
        formatMax = { rawError ->
            Translator.getString(
                R.string.SwapError_SlippageTooLow_Max,
                rawError
            )
        },
    )
}
