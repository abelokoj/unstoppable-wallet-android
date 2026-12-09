package io.horizontalsystems.walletkit.modules.multiswap

import io.horizontalsystems.walletkit.core.ethereum.CautionViewItem
import io.horizontalsystems.walletkit.modules.multiswap.sendtransaction.SlippageProbeResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal

class SwapSlippageErrorAdvisorTest {

    private val testStrings = SwapSlippageErrorAdvisor.Strings(
        title = "Slippage Too Low",
        formatSuggested = { suggestedPercent, rawError ->
            "Slippage tolerance may be too low for this swap, or the token charges a transfer fee. Tap here or open Slippage Settings and try $suggestedPercent.\n\n$rawError"
        },
        formatAboveAutoCap = { requiredPercent, autoCapPercent, rawError ->
            "This token needs about $requiredPercent slippage, which exceeds the $autoCapPercent Auto Slippage limit. Tap here to set it manually if you want to proceed.\n\n$rawError"
        },
        formatUnswappable = { rawError ->
            "Even at maximum slippage, this swap failed on-chain. This token may restrict transfers or be incompatible with this route.\n\n$rawError"
        },
        formatMax = { rawError ->
            "This swap failed due to slippage or a token transfer fee, even at the maximum slippage setting.\n\n$rawError"
        },
    )

    @Test
    fun `recognizes PancakeSwap, Uniswap V2, Uniswap V3, and aggregator slippage reverts`() {
        val matching = listOf(
            "Unexpected error: execution reverted: Pancake: K",
            "execution reverted: PancakeSwap: K",
            "Unexpected error: execution reverted: PancakeRouter: INSUFFICIENT_OUTPUT_AMOUNT",
            "Unexpected error: execution reverted: UniswapV2: K",
            "Unexpected error: execution reverted: UniswapV2Router: INSUFFICIENT_OUTPUT_AMOUNT",
            "Unexpected error: execution reverted: Too little received",
            "execution reverted: V3TooLittleReceived",
            "execution reverted: V2TooLittleReceived",
            "execution reverted: Return amount is not enough",
            "execution reverted: MinimalOutputBalanceViolation",
            "execution reverted: K",
        )
        matching.forEach { message ->
            assertTrue("Expected slippage revert match for: $message", SwapSlippageErrorAdvisor.isSlippageRevert(message))
        }
    }

    @Test
    fun `ignores non-slippage EVM errors`() {
        val unrelated = listOf(
            "",
            "Insufficient BNB balance for network fee",
            "Unexpected error: execution reverted: TransferHelper: TRANSFER_FROM_FAILED",
            "Unexpected error: execution reverted: PancakeRouter: EXPIRED",
            "Unexpected error: execution reverted: ERC20: transfer amount exceeds allowance",
            "nonce too low",
        )
        unrelated.forEach { message ->
            assertFalse("Unexpected slippage revert match for: $message", SwapSlippageErrorAdvisor.isSlippageRevert(message))
        }
    }

    @Test
    fun `WikiCat Pancake K error at default slippage prepends explanation and suggests 3 percent`() {
        val raw = "Unexpected error: execution reverted: Pancake: K"
        val cautions = listOf(CautionViewItem("Error", raw, CautionViewItem.Type.Error))

        val (enriched, suggested) = SwapSlippageErrorAdvisor.enrichCautions(
            cautions = cautions,
            currentSlippage = BigDecimal("0.5"),
            slippageEditable = true,
            strings = testStrings,
        )

        assertEquals(BigDecimal("3"), suggested)
        assertEquals(1, enriched.size)
        val item = enriched.single()
        assertEquals("Slippage Too Low", item.title)
        assertTrue(item.text.startsWith("Slippage tolerance may be too low"))
        assertTrue(item.text.contains("try 3%"))
        assertTrue(item.text.endsWith(raw))
        assertTrue(item.text.indexOf("try 3%") < item.text.indexOf("Pancake: K"))
    }

    @Test
    fun `WikiCat PancakeRouter INSUFFICIENT_OUTPUT_AMOUNT at 1 percent also suggests 3 percent`() {
        val raw = "Unexpected error: execution reverted: PancakeRouter: INSUFFICIENT_OUTPUT_AMOUNT"
        val advice = SwapSlippageErrorAdvisor.adviceFor(raw, BigDecimal("1"), true, testStrings)

        assertNotNull(advice)
        assertEquals(BigDecimal("3"), advice!!.suggestedSlippage)
        assertTrue(advice.text.contains("try 3%"))
        assertTrue(advice.text.endsWith(raw))
    }

    @Test
    fun `Uniswap V2 K error prepends friendly message before raw revert`() {
        val raw = "Unexpected error: execution reverted: UniswapV2: K"
        val advice = SwapSlippageErrorAdvisor.adviceFor(raw, BigDecimal("0.5"), true, testStrings)

        assertNotNull(advice)
        assertEquals("Slippage Too Low", advice!!.title)
        assertEquals(BigDecimal("3"), advice.suggestedSlippage)
        assertTrue(advice.text.indexOf("Slippage tolerance may be too low") < advice.text.indexOf("UniswapV2: K"))
    }

    @Test
    fun `suggested slippage steps smoothly up the ladder and stops at max 50 percent`() {
        assertEquals(BigDecimal("3"), SwapSlippageErrorAdvisor.suggestSlippage(BigDecimal("0.5")))
        assertEquals(BigDecimal("3"), SwapSlippageErrorAdvisor.suggestSlippage(BigDecimal("2")))
        assertEquals(BigDecimal("5"), SwapSlippageErrorAdvisor.suggestSlippage(BigDecimal("3")))
        assertEquals(BigDecimal("8"), SwapSlippageErrorAdvisor.suggestSlippage(BigDecimal("5")))
        assertEquals(BigDecimal("12"), SwapSlippageErrorAdvisor.suggestSlippage(BigDecimal("8")))
        assertEquals(BigDecimal("15"), SwapSlippageErrorAdvisor.suggestSlippage(BigDecimal("12")))
        assertEquals(BigDecimal("20"), SwapSlippageErrorAdvisor.suggestSlippage(BigDecimal("15")))
        assertEquals(BigDecimal("25"), SwapSlippageErrorAdvisor.suggestSlippage(BigDecimal("20")))
        assertEquals(BigDecimal("30"), SwapSlippageErrorAdvisor.suggestSlippage(BigDecimal("25")))
        assertEquals(BigDecimal("40"), SwapSlippageErrorAdvisor.suggestSlippage(BigDecimal("30")))
        assertEquals(BigDecimal("50"), SwapSlippageErrorAdvisor.suggestSlippage(BigDecimal("40")))
        assertNull(SwapSlippageErrorAdvisor.suggestSlippage(BigDecimal("50")))
    }

    @Test
    fun `max slippage or non-editable slippage still explains error without suggesting invalid value`() {
        val raw = "Unexpected error: execution reverted: Too little received"
        val atMax = SwapSlippageErrorAdvisor.adviceFor(raw, BigDecimal("50"), true, testStrings)
        assertNotNull(atMax)
        assertNull(atMax!!.suggestedSlippage)
        assertTrue(atMax.text.startsWith("This swap failed due to slippage"))
        assertTrue(atMax.text.endsWith(raw))

        val nonEditable = SwapSlippageErrorAdvisor.adviceFor(raw, BigDecimal("0.5"), false, testStrings)
        assertNotNull(nonEditable)
        assertNull(nonEditable!!.suggestedSlippage)
        assertTrue(nonEditable.text.endsWith(raw))
    }

    @Test
    fun `warnings and non-slippage cautions pass through unchanged`() {
        val original = listOf(
            CautionViewItem("Warning", "Pancake: K", CautionViewItem.Type.Warning),
            CautionViewItem("Error", "Insufficient BNB balance", CautionViewItem.Type.Error),
        )
        val (enriched, suggested) = SwapSlippageErrorAdvisor.enrichCautions(
            cautions = original,
            currentSlippage = BigDecimal("0.5"),
            slippageEditable = true,
            strings = testStrings,
        )
        assertNull(suggested)
        assertEquals(original, enriched)
    }

    @Test
    fun `detected probe result overrides ladder with exact measured slippage in manual mode`() {
        val raw = "Unexpected error: execution reverted: PancakeRouter: INSUFFICIENT_OUTPUT_AMOUNT"
        val advice = SwapSlippageErrorAdvisor.adviceFor(
            rawMessage = raw,
            currentSlippage = BigDecimal("0.5"),
            slippageEditable = true,
            strings = testStrings,
            probeResult = SlippageProbeResult.Detected(
                minimumPassingPercent = BigDecimal("6"),
                recommendedPercent = BigDecimal("7"),
            ),
            autoSlippageEnabled = false,
        )

        assertNotNull(advice)
        assertEquals(BigDecimal("7"), advice!!.suggestedSlippage)
        assertTrue(advice.text.contains("try 7%"))
        assertTrue(advice.text.endsWith(raw))
    }

    @Test
    fun `detected probe above 13 percent auto cap warns clearly and offers manual override`() {
        val raw = "Unexpected error: execution reverted: PancakeRouter: INSUFFICIENT_OUTPUT_AMOUNT"
        val atBoundary = SwapSlippageErrorAdvisor.adviceFor(
            rawMessage = raw,
            currentSlippage = BigDecimal("1"),
            slippageEditable = true,
            strings = testStrings,
            probeResult = SlippageProbeResult.Detected(
                minimumPassingPercent = BigDecimal("13"),
                recommendedPercent = BigDecimal("14"),
            ),
            autoSlippageEnabled = true,
        )

        assertNotNull(atBoundary)
        assertEquals(BigDecimal("14"), atBoundary!!.suggestedSlippage)
        assertTrue(atBoundary.text.contains("needs about 14% slippage"))
        assertTrue(atBoundary.text.contains("exceeds the 13% Auto Slippage limit"))
        assertTrue(atBoundary.text.endsWith(raw))

        val advice = SwapSlippageErrorAdvisor.adviceFor(
            rawMessage = raw,
            currentSlippage = BigDecimal("1"),
            slippageEditable = true,
            strings = testStrings,
            probeResult = SlippageProbeResult.Detected(
                minimumPassingPercent = BigDecimal("20"),
                recommendedPercent = BigDecimal("21"),
            ),
            autoSlippageEnabled = true,
        )

        assertNotNull(advice)
        assertEquals(BigDecimal("21"), advice!!.suggestedSlippage)
        assertTrue(advice.text.contains("needs about 21% slippage"))
        assertTrue(advice.text.contains("exceeds the 13% Auto Slippage limit"))
        assertTrue(advice.text.endsWith(raw))
    }

    @Test
    fun `unswappable probe warns without suggesting a misleading slippage`() {
        val raw = "Unexpected error: execution reverted: PancakeRouter: INSUFFICIENT_OUTPUT_AMOUNT"
        val advice = SwapSlippageErrorAdvisor.adviceFor(
            rawMessage = raw,
            currentSlippage = BigDecimal("0.5"),
            slippageEditable = true,
            strings = testStrings,
            probeResult = SlippageProbeResult.ExceedsMaxSlippage,
            autoSlippageEnabled = true,
        )

        assertNotNull(advice)
        assertNull(advice!!.suggestedSlippage)
        assertTrue(advice.text.startsWith("Even at maximum slippage, this swap failed on-chain."))
        assertTrue(advice.text.endsWith(raw))
    }
}
