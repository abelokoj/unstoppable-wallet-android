package io.horizontalsystems.walletkit.modules.multiswap.sendtransaction

import io.horizontalsystems.walletkit.modules.multiswap.sendtransaction.EvmSlippageProbe.CallOutcome
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal
import java.math.BigInteger

class EvmSlippageProbeTest {

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.removePrefix("0x")
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    private fun buildV2Calldata(selectorHex: String, word0: BigInteger, word1: BigInteger): ByteArray {
        val selector = hexToBytes(selectorHex)
        val body = ByteArray(32 * 5)
        fun writeWord(index: Int, value: BigInteger) {
            val raw = value.toByteArray()
            val srcStart = if (raw.size > 32 && raw[0] == 0.toByte()) raw.size - 32 else 0
            val len = (raw.size - srcStart).coerceAtMost(32)
            raw.copyInto(body, destinationOffset = index * 32 + (32 - len), startIndex = srcStart, endIndex = srcStart + len)
        }
        writeWord(0, word0)
        writeWord(1, word1)
        return selector + body
    }

    private fun readWord(calldata: ByteArray, offset: Int): BigInteger =
        BigInteger(1, calldata.copyOfRange(offset, offset + 32))

    @Test
    fun `identifies amountOutMin offset for all 6 standard V2 exact-input selectors and rejects unknown selectors`() {
        val ethInSelectors = listOf("7ff36ab5", "b6f9de95")
        val tokenInSelectors = listOf("38ed1739", "5c11d795", "18cbafe5", "791ac947")

        ethInSelectors.forEach { sel ->
            val data = buildV2Calldata(sel, BigInteger.valueOf(9950), BigInteger.ZERO)
            assertEquals("Expected offset 4 for $sel", 4, EvmSlippageProbe.amountOutMinOffset(data))
        }
        tokenInSelectors.forEach { sel ->
            val data = buildV2Calldata(sel, BigInteger.valueOf(10000), BigInteger.valueOf(9950))
            assertEquals("Expected offset 36 for $sel", 36, EvmSlippageProbe.amountOutMinOffset(data))
        }

        // Uniswap V3 exactInputSingle selector should be unsupported
        val v3Data = buildV2Calldata("414bf389", BigInteger.ONE, BigInteger.ONE)
        assertNull(EvmSlippageProbe.amountOutMinOffset(v3Data))
    }

    @Test
    fun `patches amountOutMin in-place without mutating original calldata`() {
        val original = buildV2Calldata("b6f9de95", BigInteger.valueOf(995_000), BigInteger.valueOf(128))
        val patched = EvmSlippageProbe.withAmountOutMin(original, 4, BigInteger.valueOf(970_000))

        assertEquals(BigInteger.valueOf(995_000), readWord(original, 4))
        assertEquals(BigInteger.valueOf(970_000), readWord(patched, 4))
        assertEquals(BigInteger.valueOf(128), readWord(patched, 36))
    }

    @Test
    fun `WikiCat 2 percent buy tax is detected in one batch as 2 percent min and 3 percent recommended`() = runBlocking {
        val nominalOut = BigInteger("100000000000000000000") // 100 WKC
        val actualReceived = BigInteger("98010000000000000000") // 1.99% tax -> 98.01 WKC
        val input = buildV2Calldata("b6f9de95", EvmSlippageProbe.minOutForSlippage(nominalOut, BigDecimal("0.5")), BigInteger.ZERO)

        var batchCalls = 0
        var singleCalls = 0
        val result = EvmSlippageProbe.probeWithExecutor(
            input = input,
            offset = 4,
            nominalOutRaw = nominalOut,
            currentSlippage = BigDecimal("0.5"),
            batchExecutor = { calldatas ->
                batchCalls++
                calldatas.map { data ->
                    val minOut = readWord(data, 4)
                    if (actualReceived >= minOut) CallOutcome.SUCCEEDED else CallOutcome.REVERTED
                }
            },
            singleExecutor = {
                singleCalls++
                CallOutcome.TRANSPORT_ERROR
            },
        )

        assertEquals(1, batchCalls)
        assertEquals(0, singleCalls)
        assertEquals(
            SlippageProbeResult.Detected(
                minimumPassingPercent = BigDecimal("2"),
                recommendedPercent = BigDecimal("3"),
            ),
            result,
        )
    }

    @Test
    fun `4 percent buy and 7 percent sell tax each resolve in one batch to exact tax plus 1 percent`() = runBlocking {
        val nominalOut = BigInteger("100000000000000000000")

        // 4% buy tax -> minimum 4%, recommends 5%
        val buyReceived = BigInteger("96000000000000000000")
        val buyInput = buildV2Calldata("b6f9de95", EvmSlippageProbe.minOutForSlippage(nominalOut, BigDecimal("0.5")), BigInteger.ZERO)
        var buyBatches = 0
        val buyResult = EvmSlippageProbe.probeWithExecutor(
            input = buyInput,
            offset = 4,
            nominalOutRaw = nominalOut,
            currentSlippage = BigDecimal("0.5"),
            batchExecutor = { calldatas ->
                buyBatches++
                calldatas.map { data ->
                    if (buyReceived >= readWord(data, 4)) CallOutcome.SUCCEEDED else CallOutcome.REVERTED
                }
            },
            singleExecutor = { CallOutcome.TRANSPORT_ERROR },
        )
        assertEquals(1, buyBatches)
        assertEquals(
            SlippageProbeResult.Detected(BigDecimal("4"), BigDecimal("5")),
            buyResult,
        )

        // 7% sell tax -> minimum 7%, recommends 8%
        val sellReceived = BigInteger("93000000000000000000")
        val sellInput = buildV2Calldata("791ac947", nominalOut, EvmSlippageProbe.minOutForSlippage(nominalOut, BigDecimal("0.5")))
        var sellBatches = 0
        val sellResult = EvmSlippageProbe.probeWithExecutor(
            input = sellInput,
            offset = 36,
            nominalOutRaw = nominalOut,
            currentSlippage = BigDecimal("0.5"),
            batchExecutor = { calldatas ->
                sellBatches++
                calldatas.map { data ->
                    if (sellReceived >= readWord(data, 36)) CallOutcome.SUCCEEDED else CallOutcome.REVERTED
                }
            },
            singleExecutor = { CallOutcome.TRANSPORT_ERROR },
        )
        assertEquals(1, sellBatches)
        assertEquals(
            SlippageProbeResult.Detected(BigDecimal("7"), BigDecimal("8")),
            sellResult,
        )
    }

    @Test
    fun `high tax 18 percent sell token refines to exact 18 percent min and 19 percent recommended`() = runBlocking {
        val nominalOut = BigInteger("1000000000000000000") // 1 BNB
        val actualReceived = BigInteger("820000000000000000") // 18% sell tax -> 0.82 BNB
        val input = buildV2Calldata("791ac947", BigInteger("100000000000000000000"), EvmSlippageProbe.minOutForSlippage(nominalOut, BigDecimal("0.5")))

        var batchCalls = 0
        val result = EvmSlippageProbe.probeWithExecutor(
            input = input,
            offset = 36,
            nominalOutRaw = nominalOut,
            currentSlippage = BigDecimal("0.5"),
            batchExecutor = { calldatas ->
                batchCalls++
                calldatas.map { data ->
                    val minOut = readWord(data, 36)
                    if (actualReceived >= minOut) CallOutcome.SUCCEEDED else CallOutcome.REVERTED
                }
            },
            singleExecutor = { CallOutcome.TRANSPORT_ERROR },
        )

        assertEquals(2, batchCalls)
        assertEquals(
            SlippageProbeResult.Detected(
                minimumPassingPercent = BigDecimal("18"),
                recommendedPercent = BigDecimal("19"),
            ),
            result,
        )
    }

    @Test
    fun `falls back to binary search single calls when RPC rejects JSON-RPC batch`() = runBlocking {
        val nominalOut = BigInteger("100000000000000000000")
        val actualReceived = BigInteger("93000000000000000000") // 7% tax -> needs 7%, recommends 8%
        val input = buildV2Calldata("5c11d795", BigInteger.TEN, EvmSlippageProbe.minOutForSlippage(nominalOut, BigDecimal("0.5")))

        var singleCalls = 0
        val result = EvmSlippageProbe.probeWithExecutor(
            input = input,
            offset = 36,
            nominalOutRaw = nominalOut,
            currentSlippage = BigDecimal("0.5"),
            batchExecutor = { null }, // RPC refuses batch arrays
            singleExecutor = { data ->
                singleCalls++
                val minOut = readWord(data, 36)
                if (actualReceived >= minOut) CallOutcome.SUCCEEDED else CallOutcome.REVERTED
            },
        )

        assertTrue("Binary search should finish in <= 7 calls, took $singleCalls", singleCalls <= 7)
        assertEquals(
            SlippageProbeResult.Detected(
                minimumPassingPercent = BigDecimal("7"),
                recommendedPercent = BigDecimal("8"),
            ),
            result,
        )
    }

    @Test
    fun `returns ExceedsMaxSlippage when token reverts even at 49 percent`() = runBlocking {
        val nominalOut = BigInteger("1000000000000000000")
        val input = buildV2Calldata("b6f9de95", BigInteger("995000000000000000"), BigInteger.ZERO)

        val result = EvmSlippageProbe.probeWithExecutor(
            input = input,
            offset = 4,
            nominalOutRaw = nominalOut,
            currentSlippage = BigDecimal("0.5"),
            batchExecutor = { calldatas -> calldatas.map { CallOutcome.REVERTED } },
            singleExecutor = { CallOutcome.REVERTED },
        )

        assertEquals(SlippageProbeResult.ExceedsMaxSlippage, result)
    }

    @Test
    fun `resolveNominalOutRaw falls back to inverting calldata amountOutMin when expectedAmountOut is null`() {
        val encodedMin = BigInteger("995000")
        val input = buildV2Calldata("b6f9de95", encodedMin, BigInteger.ZERO)
        val nominal = EvmSlippageProbe.resolveNominalOutRaw(
            input = input,
            offset = 4,
            currentSlippage = BigDecimal("0.5"),
            expectedAmountOut = null,
            outputDecimals = 18,
        )
        assertNotNull(nominal)
        assertEquals(BigInteger("1000000"), nominal)
    }
}
