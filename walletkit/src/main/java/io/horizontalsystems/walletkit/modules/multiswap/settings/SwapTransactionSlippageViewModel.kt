package io.horizontalsystems.walletkit.modules.multiswap.settings

import androidx.lifecycle.viewmodel.CreationExtras
import io.horizontalsystems.walletkit.R
import io.horizontalsystems.walletkit.core.ViewModelUiState
import io.horizontalsystems.walletkit.core.ethereum.CautionViewItem
import io.horizontalsystems.walletkit.core.providers.Translator
import io.horizontalsystems.walletkit.modules.multiswap.providers.IMultiSwapProvider
import java.math.BigDecimal

class SwapTransactionSlippageViewModel internal constructor(
    private val initialSlippage: BigDecimal,
    private val initialAutoEnabled: Boolean,
    private val strings: ValidationStrings,
    private val emitToUi: Boolean = true,
) : ViewModelUiState<SwapTransactionSlippageUiState>() {

    constructor(
        initialSlippage: BigDecimal,
        initialAutoEnabled: Boolean = true,
    ) : this(initialSlippage, initialAutoEnabled, defaultValidationStrings(), emitToUi = true)

    internal data class ValidationStrings(
        val errorZeroTitle: () -> String,
        val errorTooLowText: () -> String,
        val title: () -> String,
        val errorTooHighText: (String) -> String,
        val warningUnusualText: () -> String,
    )

    private var slippage: BigDecimal = initialSlippage
    private var autoEnabled: Boolean = initialAutoEnabled
    private var caution: CautionViewItem? = null
    private var isValid: Boolean = true

    init {
        validateAndUpdateCaution()
    }

    override fun createState() = SwapTransactionSlippageUiState(
        slippage = slippage,
        autoEnabled = autoEnabled,
        caution = caution,
        applyEnabled = isValid,
        resetEnabled = !autoEnabled || slippage.compareTo(DEFAULT_SLIPPAGE) != 0
    )

    internal fun snapshotState(): SwapTransactionSlippageUiState = createState()

    private fun publishState() {
        if (emitToUi) {
            emitState()
        }
    }

    fun onToggleAuto(enabled: Boolean) {
        if (autoEnabled == enabled) return
        autoEnabled = enabled
        validateAndUpdateCaution()
        publishState()
    }

    fun onSlippageChange(value: BigDecimal) {
        autoEnabled = false
        slippage = value
        validateAndUpdateCaution()
        publishState()
    }

    fun onIncrement() {
        autoEnabled = false
        val newValue = slippage + STEP
        if (newValue <= MAX_SLIPPAGE) {
            slippage = newValue
        }
        validateAndUpdateCaution()
        publishState()
    }

    fun onDecrement() {
        autoEnabled = false
        val newValue = slippage - STEP
        if (newValue >= MIN_SLIPPAGE) {
            slippage = newValue
        }
        validateAndUpdateCaution()
        publishState()
    }

    fun onReset() {
        autoEnabled = true
        slippage = DEFAULT_SLIPPAGE
        validateAndUpdateCaution()
        publishState()
    }

    private fun validateAndUpdateCaution() {
        if (autoEnabled) {
            isValid = true
            caution = null
            return
        }
        when {
            slippage < MIN_SLIPPAGE -> {
                isValid = false
                caution = CautionViewItem(
                    title = strings.errorZeroTitle(),
                    text = strings.errorTooLowText(),
                    type = CautionViewItem.Type.Error
                )
            }
            slippage > MAX_SLIPPAGE -> {
                isValid = false
                caution = CautionViewItem(
                    title = strings.title(),
                    text = strings.errorTooHighText(MAX_SLIPPAGE.toPlainString()),
                    type = CautionViewItem.Type.Error
                )
            }
            slippage > WARNING_THRESHOLD -> {
                isValid = true
                caution = CautionViewItem(
                    title = strings.title(),
                    text = strings.warningUnusualText(),
                    type = CautionViewItem.Type.Warning
                )
            }
            else -> {
                isValid = true
                caution = null
            }
        }
    }

    companion object {
        val DEFAULT_SLIPPAGE: BigDecimal = IMultiSwapProvider.DEFAULT_SLIPPAGE
        val MIN_SLIPPAGE: BigDecimal = BigDecimal("0.01")
        val MAX_SLIPPAGE: BigDecimal = BigDecimal("50")
        val WARNING_THRESHOLD: BigDecimal = BigDecimal("5")
        val STEP: BigDecimal = BigDecimal("0.5")
        const val DECIMALS = 2

        private fun defaultValidationStrings() = ValidationStrings(
            errorZeroTitle = { Translator.getString(R.string.SwapSettings_Error_SlippageZero) },
            errorTooLowText = { Translator.getString(R.string.SwapSettings_Error_SlippageTooLow) },
            title = { Translator.getString(R.string.SwapSettings_SlippageTitle) },
            errorTooHighText = { max -> Translator.getString(R.string.SwapSettings_Error_SlippageTooHigh, max) },
            warningUnusualText = { Translator.getString(R.string.SwapSettings_Warning_UnusualSlippage) },
        )

        fun init(
            initialSlippage: BigDecimal,
            initialAutoEnabled: Boolean = true,
        ): CreationExtras.() -> SwapTransactionSlippageViewModel = {
            SwapTransactionSlippageViewModel(initialSlippage, initialAutoEnabled)
        }
    }
}

data class SwapTransactionSlippageUiState(
    val slippage: BigDecimal,
    val autoEnabled: Boolean,
    val caution: CautionViewItem?,
    val applyEnabled: Boolean,
    val resetEnabled: Boolean
)
