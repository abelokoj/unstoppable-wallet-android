package io.horizontalsystems.walletkit.modules.multiswap.sendtransaction

import java.math.BigDecimal

/**
 * Outcome of probing an EVM swap on-chain via read-only `eth_call` across relaxed
 * `amountOutMin` thresholds to discover the actual slippage required for a buy or sell.
 */
sealed interface SlippageProbeResult {
    /**
     * [minimumPassingPercent] is the lowest candidate slippage that executed without reverting,
     * and [recommendedPercent] includes a small price-movement buffer (capped at 50%).
     */
    data class Detected(
        val minimumPassingPercent: BigDecimal,
        val recommendedPercent: BigDecimal,
    ) : SlippageProbeResult

    /** Even probing up to the maximum allowed slippage still reverted on-chain. */
    data object ExceedsMaxSlippage : SlippageProbeResult

    /** Calldata format is not a supported V2 swap or the RPC probe could not complete. */
    data object UnsupportedOrUnavailable : SlippageProbeResult
}
