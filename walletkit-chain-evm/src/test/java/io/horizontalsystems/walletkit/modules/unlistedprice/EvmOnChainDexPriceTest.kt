package io.horizontalsystems.walletkit.modules.unlistedprice

import io.horizontalsystems.ethereumkit.crypto.CryptoUtils
import io.horizontalsystems.ethereumkit.crypto.InternalBouncyCastleProvider
import io.horizontalsystems.marketkit.models.BlockchainType
import io.horizontalsystems.walletkit.core.managers.unlistedprice.UnlistedTokenPriceRoute
import io.horizontalsystems.walletkit.modules.unlistedprice.EvmOnChainDexPriceService.Multicall3Call
import io.horizontalsystems.walletkit.modules.unlistedprice.EvmOnChainDexPriceService.Multicall3Result
import io.horizontalsystems.walletkit.modules.unlistedprice.EvmOnChainDexPriceService.PairReserves
import io.horizontalsystems.walletkit.modules.unlistedprice.EvmOnChainDexPriceService.PoolPriceCandidate
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal
import java.math.BigInteger
import java.security.Security

class EvmOnChainDexPriceTest {
    companion object {
        init {
            Security.addProvider(InternalBouncyCastleProvider.getInstance())
        }

        private const val TOKEN_ADDR = "0x1111111111111111111111111111111111111111"
        private const val QUOTE_USDC = "0xA0b86991c6218b36c1d19D4a2e9Eb0cE3606eB48"
        private const val QUOTE_WETH = "0xC02aaA39b223FE8D0A0e5C4F27eAD9083C756Cc2"
        private const val FACTORY_ADDR = "0x5C69bEe701ef814a2B6a3EDD4B1652CB9cc5aA6f"
        private const val PAIR_ADDR_A = "0x2222222222222222222222222222222222222222"
        private const val PAIR_ADDR_B = "0x3333333333333333333333333333333333333333"
        private const val PAIR_ADDR_C = "0x4444444444444444444444444444444444444444"
        private const val ZERO_ADDR = "0x0000000000000000000000000000000000000000"

        private fun selectorOf(signature: String): String =
            CryptoUtils.sha3(signature.toByteArray())
                .take(4)
                .joinToString("") { "%02x".format(it.toInt() and 0xFF) }

        private fun word(value: BigInteger): ByteArray {
            val raw = value.toByteArray()
            val out = ByteArray(32)
            val srcStart = if (raw.size > 32) raw.size - 32 else 0
            val copyLen = minOf(raw.size, 32)
            System.arraycopy(raw, srcStart, out, 32 - copyLen, copyLen)
            return out
        }

        private fun word(value: Int): ByteArray = word(BigInteger.valueOf(value.toLong()))

        private fun addressWord(address: String): ByteArray {
            val raw = EvmOnChainDexPriceService.hexToBytes(address)
            require(raw.size == 20)
            return ByteArray(12) + raw
        }

        private fun encodeReservesPayload(
            reserve0: BigInteger,
            reserve1: BigInteger,
            timestamp: Long = 1_700_000_000L,
        ): ByteArray = word(reserve0) + word(reserve1) + word(BigInteger.valueOf(timestamp))

        private fun encodeAggregate3Response(results: List<Multicall3Result>): String {
            val encodedTuples = results.map { res ->
                val paddedLen = ((res.returnData.size + 31) / 32) * 32
                val padded = ByteArray(paddedLen)
                System.arraycopy(res.returnData, 0, padded, 0, res.returnData.size)
                word(if (res.success) 1 else 0) +
                    word(64) +
                    word(res.returnData.size) +
                    padded
            }
            val headSize = results.size * 32
            val parts = mutableListOf<ByteArray>()
            parts += word(32) // outer offset
            parts += word(results.size)
            var relOffset = headSize
            for (tuple in encodedTuples) {
                parts += word(relOffset)
                relOffset += tuple.size
            }
            for (tuple in encodedTuples) {
                parts += tuple
            }
            val total = parts.sumOf { it.size }
            val merged = ByteArray(total)
            var pos = 0
            for (part in parts) {
                System.arraycopy(part, 0, merged, pos, part.size)
                pos += part.size
            }
            return "0x" + merged.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        }
    }

    @Test
    fun `selectors match canonical Keccak-256 signatures`() {
        assertEquals(selectorOf("aggregate3((address,bool,bytes)[])"), EvmOnChainDexPriceService.SELECTOR_AGGREGATE3)
        assertEquals(selectorOf("getPair(address,address)"), EvmOnChainDexPriceService.SELECTOR_GET_PAIR)
        assertEquals(selectorOf("token0()"), EvmOnChainDexPriceService.SELECTOR_TOKEN0)
        assertEquals(selectorOf("getReserves()"), EvmOnChainDexPriceService.SELECTOR_GET_RESERVES)
    }

    @Test
    fun `all configured chains have valid non-zero factories and quote tokens`() {
        val expectedChains = setOf(
            BlockchainType.Ethereum,
            BlockchainType.BinanceSmartChain,
            BlockchainType.Polygon,
            BlockchainType.Base,
            BlockchainType.ArbitrumOne,
            BlockchainType.Optimism,
            BlockchainType.Avalanche,
        )
        assertEquals(expectedChains, EvmOnChainDexPriceService.chainConfigs.keys)
        for ((_, config) in EvmOnChainDexPriceService.chainConfigs) {
            assertTrue(config.chainId > 0)
            assertTrue(config.factories.isNotEmpty())
            assertTrue(config.quotes.isNotEmpty())
            for (factory in config.factories) {
                assertNotNull("Invalid factory $factory", EvmOnChainDexPriceService.normalizeAddress(factory))
            }
            for (quote in config.quotes) {
                assertNotNull("Invalid quote ${quote.address}", EvmOnChainDexPriceService.normalizeAddress(quote.address))
                assertTrue(quote.decimals in 0..255)
            }
        }
    }

    @Test
    fun `encodeAggregate3 produces valid Solidity ABI encoding for single and multiple calls`() {
        val call0Data = EvmOnChainDexPriceService.hexToBytes("0x0dfe1681")
        val call1Data = EvmOnChainDexPriceService.encodeGetPair(TOKEN_ADDR, QUOTE_USDC)
        val encoded = EvmOnChainDexPriceService.encodeAggregate3(
            listOf(
                Multicall3Call(target = PAIR_ADDR_A, allowFailure = true, callData = call0Data),
                Multicall3Call(target = FACTORY_ADDR, allowFailure = false, callData = call1Data),
            )
        )
        assertTrue(encoded.startsWith("0x82ad56cb"))
        val raw = EvmOnChainDexPriceService.hexToBytes(encoded)
        val args = raw.copyOfRange(4, raw.size)

        // Outer offset = 32, length = 2
        assertArrayEquals(word(32), args.copyOfRange(0, 32))
        assertArrayEquals(word(2), args.copyOfRange(32, 64))

        // Elements start at args offset 64.
        // Element 0 starts at relative offset 64 (2 * 32).
        // Element 0 length = 4 words + 32 (padded 4 bytes) = 160 bytes.
        // Element 1 starts at relative offset 64 + 160 = 224.
        assertArrayEquals(word(64), args.copyOfRange(64, 96))
        assertArrayEquals(word(224), args.copyOfRange(96, 128))

        // Verify Element 0 at args offset 128
        val elem0 = args.copyOfRange(128, 288)
        assertArrayEquals(addressWord(PAIR_ADDR_A), elem0.copyOfRange(0, 32))
        assertArrayEquals(word(1), elem0.copyOfRange(32, 64))
        assertArrayEquals(word(96), elem0.copyOfRange(64, 96))
        assertArrayEquals(word(4), elem0.copyOfRange(96, 128))
        assertArrayEquals(call0Data, elem0.copyOfRange(128, 132))
        assertArrayEquals(ByteArray(28), elem0.copyOfRange(132, 160))

        // Verify Element 1 at args offset 288 (68 bytes -> padded to 96 bytes -> total 224 bytes)
        val elem1 = args.copyOfRange(288, 288 + 224)
        assertArrayEquals(addressWord(FACTORY_ADDR), elem1.copyOfRange(0, 32))
        assertArrayEquals(word(0), elem1.copyOfRange(32, 64))
        assertArrayEquals(word(96), elem1.copyOfRange(64, 96))
        assertArrayEquals(word(68), elem1.copyOfRange(96, 128))
        assertArrayEquals(call1Data, elem1.copyOfRange(128, 196))
        assertArrayEquals(ByteArray(28), elem1.copyOfRange(196, 224))
    }

    @Test
    fun `encodeAggregate3 handles empty call list`() {
        val encoded = EvmOnChainDexPriceService.encodeAggregate3(emptyList())
        val raw = EvmOnChainDexPriceService.hexToBytes(encoded)
        assertEquals(4 + 64, raw.size)
        assertArrayEquals(EvmOnChainDexPriceService.hexToBytes("0x82ad56cb"), raw.copyOfRange(0, 4))
        assertArrayEquals(word(32), raw.copyOfRange(4, 36))
        assertArrayEquals(word(0), raw.copyOfRange(36, 68))
    }

    @Test
    fun `decodeAggregate3Results decodes mixed success failure and empty results`() {
        val expected = listOf(
            Multicall3Result(success = true, returnData = addressWord(PAIR_ADDR_A)),
            Multicall3Result(success = false, returnData = ByteArray(0)),
            Multicall3Result(success = true, returnData = encodeReservesPayload(BigInteger("123456"), BigInteger("789012"))),
            Multicall3Result(success = false, returnData = byteArrayOf(0x08, 0xc3.toByte(), 0x79, 0xa0.toByte())),
        )
        val encoded = encodeAggregate3Response(expected)
        val decoded = EvmOnChainDexPriceService.decodeAggregate3Results(encoded)
        assertEquals(expected, decoded)

        // Empty array response
        val emptyEncoded = encodeAggregate3Response(emptyList())
        assertEquals(emptyList<Multicall3Result>(), EvmOnChainDexPriceService.decodeAggregate3Results(emptyEncoded))
    }

    @Test
    fun `decodeAggregate3Results rejects malformed truncated and invalid bool payloads`() {
        assertThrows(IllegalArgumentException::class.java) {
            EvmOnChainDexPriceService.decodeAggregate3Results("0x")
        }
        assertThrows(IllegalArgumentException::class.java) {
            EvmOnChainDexPriceService.decodeAggregate3Results("not-hex")
        }
        assertThrows(IllegalArgumentException::class.java) {
            EvmOnChainDexPriceService.decodeAggregate3Results("0x123")
        }
        // Invalid bool value (2 instead of 0 or 1) in first tuple
        val invalidBoolHex = "0x" + (
            word(32) + word(1) + word(32) + word(2) + word(64) + word(0)
            ).joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        assertThrows(IllegalArgumentException::class.java) {
            EvmOnChainDexPriceService.decodeAggregate3Results(invalidBoolHex)
        }
        // Out-of-bounds element count claiming 9999 elements in a 64-byte response
        val hugeCountHex = "0x" + (word(32) + word(9999))
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        assertThrows(IllegalArgumentException::class.java) {
            EvmOnChainDexPriceService.decodeAggregate3Results(hugeCountHex)
        }
    }

    @Test
    fun `getPair token0 and getReserves encode and decode accurately`() {
        val getPairData = EvmOnChainDexPriceService.encodeGetPair(TOKEN_ADDR, QUOTE_USDC)
        assertEquals(68, getPairData.size)
        assertArrayEquals(EvmOnChainDexPriceService.hexToBytes("0xe6a43905"), getPairData.copyOfRange(0, 4))
        assertArrayEquals(addressWord(TOKEN_ADDR), getPairData.copyOfRange(4, 36))
        assertArrayEquals(addressWord(QUOTE_USDC), getPairData.copyOfRange(36, 68))

        // Valid pair & token0
        assertEquals(PAIR_ADDR_A.lowercase(), EvmOnChainDexPriceService.decodePairAddress(addressWord(PAIR_ADDR_A)))
        assertEquals(QUOTE_USDC.lowercase(), EvmOnChainDexPriceService.decodeToken0(addressWord(QUOTE_USDC)))

        // Zero address, wrong length, and dirty upper bits rejected
        assertNull(EvmOnChainDexPriceService.decodePairAddress(addressWord(ZERO_ADDR)))
        assertNull(EvmOnChainDexPriceService.decodeToken0(addressWord(ZERO_ADDR)))
        assertNull(EvmOnChainDexPriceService.decodePairAddress(ByteArray(20) { 1 }))
        val dirtyWord = addressWord(PAIR_ADDR_A).also { it[0] = 0x01 }
        assertNull(EvmOnChainDexPriceService.decodePairAddress(dirtyWord))

        // Reserves
        val r0 = BigInteger("100000000000")
        val r1 = BigInteger("50000000000000000000000")
        val decodedReserves = EvmOnChainDexPriceService.decodeReserves(encodeReservesPayload(r0, r1, 1712345678L))
        assertEquals(PairReserves(r0, r1, 1712345678L), decodedReserves)

        // Wrong reserves length or overflow beyond uint112 / uint32 rejected
        assertNull(EvmOnChainDexPriceService.decodeReserves(ByteArray(64)))
        assertNull(EvmOnChainDexPriceService.decodeReserves(encodeReservesPayload(BigInteger.ONE.shiftLeft(112), r1)))
        assertNull(
            EvmOnChainDexPriceService.decodeReserves(
                word(r0) + word(r1) + word(BigInteger.ONE.shiftLeft(32))
            )
        )
    }

    @Test
    fun `spot price math handles 6 vs 18 decimals stablecoin vs wrapped native and token0 ordering`() {
        // Case 1: 18-decimal token paired with 6-decimal USDC ($1.00), token0 == token
        // 10,000 USDC (10_000 * 10^6) and 4,000 TOKEN (4_000 * 10^18) => spot = $2.50, total liquidity = $20,000
        val usdcTokenFirst = EvmOnChainDexPriceService.evaluatePoolCandidate(
            tokenAddress = TOKEN_ADDR,
            tokenDecimals = 18,
            quoteAddress = QUOTE_USDC,
            quoteDecimals = 6,
            quoteUsdPrice = BigDecimal.ONE,
            token0Address = TOKEN_ADDR,
            reserves = PairReserves(
                reserve0 = BigInteger("4000").multiply(BigInteger.TEN.pow(18)),
                reserve1 = BigInteger("10000").multiply(BigInteger.TEN.pow(6)),
                blockTimestampLast = 1L,
            ),
        )
        assertNotNull(usdcTokenFirst)
        assertEquals(0, BigDecimal("2.5").compareTo(usdcTokenFirst!!.spotPriceUsd))
        assertEquals(0, BigDecimal("10000").compareTo(usdcTokenFirst.quoteSideLiquidityUsd))
        assertEquals(0, BigDecimal("20000").compareTo(usdcTokenFirst.totalPoolLiquidityUsd))

        // Case 2: 6-decimal token paired with 18-decimal WETH ($3,000), token0 == quote (reversed order)
        // 10 WETH ($30,000) and 60,000 TOKEN (6 decimals) => spot = $0.50, total liquidity = $60,000
        val wethQuoteFirst = EvmOnChainDexPriceService.evaluatePoolCandidate(
            tokenAddress = TOKEN_ADDR,
            tokenDecimals = 6,
            quoteAddress = QUOTE_WETH,
            quoteDecimals = 18,
            quoteUsdPrice = BigDecimal("3000"),
            token0Address = QUOTE_WETH,
            reserves = PairReserves(
                reserve0 = BigInteger("10").multiply(BigInteger.TEN.pow(18)),
                reserve1 = BigInteger("60000").multiply(BigInteger.TEN.pow(6)),
                blockTimestampLast = 1L,
            ),
        )
        assertNotNull(wethQuoteFirst)
        assertEquals(0, BigDecimal("0.5").compareTo(wethQuoteFirst!!.spotPriceUsd))
        assertEquals(0, BigDecimal("30000").compareTo(wethQuoteFirst.quoteSideLiquidityUsd))
        assertEquals(0, BigDecimal("60000").compareTo(wethQuoteFirst.totalPoolLiquidityUsd))

        // Case 3: Non-terminating division (10,000 / 30,000 = 0.3333...) completes cleanly with DECIMAL128
        val nonTerminating = EvmOnChainDexPriceService.evaluatePoolCandidate(
            tokenAddress = TOKEN_ADDR,
            tokenDecimals = 18,
            quoteAddress = QUOTE_USDC,
            quoteDecimals = 6,
            quoteUsdPrice = BigDecimal.ONE,
            token0Address = TOKEN_ADDR,
            reserves = PairReserves(
                reserve0 = BigInteger("30000").multiply(BigInteger.TEN.pow(18)),
                reserve1 = BigInteger("10000").multiply(BigInteger.TEN.pow(6)),
                blockTimestampLast = 1L,
            ),
        )
        assertNotNull(nonTerminating)
        assertTrue(nonTerminating!!.spotPriceUsd > BigDecimal("0.3333333333"))
        assertTrue(nonTerminating.spotPriceUsd < BigDecimal("0.3333333334"))

        // Case 4: Unrelated token0 address rejected
        assertNull(
            EvmOnChainDexPriceService.evaluatePoolCandidate(
                tokenAddress = TOKEN_ADDR,
                tokenDecimals = 18,
                quoteAddress = QUOTE_USDC,
                quoteDecimals = 6,
                quoteUsdPrice = BigDecimal.ONE,
                token0Address = PAIR_ADDR_C,
                reserves = PairReserves(
                    reserve0 = BigInteger("10000").multiply(BigInteger.TEN.pow(18)),
                    reserve1 = BigInteger("10000").multiply(BigInteger.TEN.pow(6)),
                    blockTimestampLast = 1L,
                ),
            )
        )

        // Case 5: Zero reserves rejected
        assertNull(
            EvmOnChainDexPriceService.evaluatePoolCandidate(
                tokenAddress = TOKEN_ADDR,
                tokenDecimals = 18,
                quoteAddress = QUOTE_USDC,
                quoteDecimals = 6,
                quoteUsdPrice = BigDecimal.ONE,
                token0Address = TOKEN_ADDR,
                reserves = PairReserves(BigInteger.ZERO, BigInteger("10000000000"), 1L),
            )
        )
    }

    @Test
    fun `anti-spoofing liquidity gate rejects dust pools, accepts 500 USD pools, and selects deepest pool`() {
        // $49.999999 quote side (< $50 quote side / < $100 total) must be rejected
        val belowThreshold = EvmOnChainDexPriceService.evaluatePoolCandidate(
            tokenAddress = TOKEN_ADDR,
            tokenDecimals = 18,
            quoteAddress = QUOTE_USDC,
            quoteDecimals = 6,
            quoteUsdPrice = BigDecimal.ONE,
            token0Address = TOKEN_ADDR,
            reserves = PairReserves(
                reserve0 = BigInteger("1").multiply(BigInteger.TEN.pow(18)),
                reserve1 = BigInteger("49999999"),
                blockTimestampLast = 1L,
            ),
        )
        assertNull(belowThreshold)

        // Exactly $50 quote side ($100 total pool liquidity) must be accepted
        val exactThreshold = EvmOnChainDexPriceService.evaluatePoolCandidate(
            tokenAddress = TOKEN_ADDR,
            tokenDecimals = 18,
            quoteAddress = QUOTE_USDC,
            quoteDecimals = 6,
            quoteUsdPrice = BigDecimal.ONE,
            token0Address = TOKEN_ADDR,
            reserves = PairReserves(
                reserve0 = BigInteger("50").multiply(BigInteger.TEN.pow(18)),
                reserve1 = BigInteger("50000000"),
                blockTimestampLast = 1L,
            ),
        )
        assertNotNull(exactThreshold)
        assertEquals(0, BigDecimal("1").compareTo(exactThreshold!!.spotPriceUsd))
        assertEquals(0, BigDecimal("100").compareTo(exactThreshold.totalPoolLiquidityUsd))

        // $500 total liquidity pool ($250 USDC + 1,000 TOKEN => $0.25/token) must be accepted
        val smallGenuinePool = EvmOnChainDexPriceService.evaluatePoolCandidate(
            tokenAddress = TOKEN_ADDR,
            tokenDecimals = 18,
            quoteAddress = QUOTE_USDC,
            quoteDecimals = 6,
            quoteUsdPrice = BigDecimal.ONE,
            token0Address = TOKEN_ADDR,
            reserves = PairReserves(
                reserve0 = BigInteger("1000").multiply(BigInteger.TEN.pow(18)),
                reserve1 = BigInteger("250000000"),
                blockTimestampLast = 1L,
            ),
        )
        assertNotNull(smallGenuinePool)
        assertEquals(0, BigDecimal("0.25").compareTo(smallGenuinePool!!.spotPriceUsd))
        assertEquals(0, BigDecimal("500").compareTo(smallGenuinePool.totalPoolLiquidityUsd))

        // Select deepest pool among multiple valid candidates
        val selected = EvmOnChainDexPriceService.selectBestPoolPrice(
            listOf(
                PoolPriceCandidate(BigDecimal("9.99"), BigDecimal("6000"), BigDecimal("12000")),
                PoolPriceCandidate(BigDecimal("1.25"), BigDecimal("250000"), BigDecimal("500000")),
                PoolPriceCandidate(BigDecimal("1.30"), BigDecimal("45000"), BigDecimal("90000")),
            )
        )
        assertNotNull(selected)
        assertEquals(0, BigDecimal("1.25").compareTo(selected!!.usdPrice))
        assertNull(selected.change24h)
        assertEquals(UnlistedTokenPriceRoute.OnChainDex, selected.route)
        assertEquals(0, BigDecimal("500000").compareTo(selected.liquidityUsd!!))

        assertNull(EvmOnChainDexPriceService.selectBestPoolPrice(emptyList()))
    }

    @Test
    fun `invalid and zero addresses are rejected`() {
        assertNull(EvmOnChainDexPriceService.normalizeAddress(ZERO_ADDR))
        assertNull(EvmOnChainDexPriceService.normalizeAddress("0x1234"))
        assertNull(EvmOnChainDexPriceService.normalizeAddress("1111111111111111111111111111111111111111"))
        assertNull(EvmOnChainDexPriceService.normalizeAddress("0xZZZZ111111111111111111111111111111111111"))

        assertThrows(IllegalArgumentException::class.java) {
            EvmOnChainDexPriceService.encodeGetPair(ZERO_ADDR, QUOTE_USDC)
        }
        assertThrows(IllegalArgumentException::class.java) {
            EvmOnChainDexPriceService.encodeAggregate3(
                listOf(Multicall3Call(target = ZERO_ADDR, allowFailure = true, callData = byteArrayOf(1, 2, 3, 4)))
            )
        }
        assertNull(
            EvmOnChainDexPriceService.evaluatePoolCandidate(
                tokenAddress = ZERO_ADDR,
                tokenDecimals = 18,
                quoteAddress = QUOTE_USDC,
                quoteDecimals = 6,
                quoteUsdPrice = BigDecimal.ONE,
                token0Address = QUOTE_USDC,
                reserves = PairReserves(BigInteger.TEN.pow(12), BigInteger.TEN.pow(18), 1L),
            )
        )
        // Same token and quote rejected
        assertNull(
            EvmOnChainDexPriceService.evaluatePoolCandidate(
                tokenAddress = QUOTE_USDC,
                tokenDecimals = 6,
                quoteAddress = QUOTE_USDC,
                quoteDecimals = 6,
                quoteUsdPrice = BigDecimal.ONE,
                token0Address = QUOTE_USDC,
                reserves = PairReserves(BigInteger.TEN.pow(12), BigInteger.TEN.pow(12), 1L),
            )
        )
    }

    @Test
    fun `buildEligibleQuotes skips self and skips wrapped native without positive native price`() {
        val ethConfig = EvmOnChainDexPriceService.chainConfigs.getValue(BlockchainType.Ethereum)

        // Without nativeUsdPrice, WETH is omitted
        val noNative = EvmOnChainDexPriceService.buildEligibleQuotes(ethConfig, TOKEN_ADDR.lowercase(), null)
        assertEquals(listOf("USDC", "USDT"), noNative.map { it.quote.symbol })

        // With zero or negative nativeUsdPrice, WETH is omitted
        val zeroNative = EvmOnChainDexPriceService.buildEligibleQuotes(ethConfig, TOKEN_ADDR.lowercase(), BigDecimal.ZERO)
        assertEquals(listOf("USDC", "USDT"), zeroNative.map { it.quote.symbol })

        // With positive nativeUsdPrice, WETH is included with that USD price
        val withNative = EvmOnChainDexPriceService.buildEligibleQuotes(ethConfig, TOKEN_ADDR.lowercase(), BigDecimal("2500"))
        assertEquals(listOf("USDC", "USDT", "WETH"), withNative.map { it.quote.symbol })
        assertEquals(0, BigDecimal("2500").compareTo(withNative.last().usdPrice))

        // Querying USDC skips USDC itself
        val queryUsdc = EvmOnChainDexPriceService.buildEligibleQuotes(ethConfig, QUOTE_USDC.lowercase(), BigDecimal("2500"))
        assertEquals(listOf("USDT", "WETH"), queryUsdc.map { it.quote.symbol })
    }

    @Test
    fun `two-step resolveWithMulticall ignores spoofed dust pool and returns deepest pool price`() = runBlocking {
        val ethConfig = EvmOnChainDexPriceService.chainConfigs.getValue(BlockchainType.Ethereum)
        val normalizedToken = EvmOnChainDexPriceService.normalizeAddress(TOKEN_ADDR)!!
        val quotes = EvmOnChainDexPriceService.buildEligibleQuotes(ethConfig, normalizedToken, BigDecimal("2500"))
        // 2 factories x 3 quotes = 6 Step-1 queries:
        // [0] UniV2 + USDC  -> PAIR_ADDR_A (spoofed dust pool: $500 USDC at $500/token -> REJECTED)
        // [1] UniV2 + USDT  -> failed call
        // [2] UniV2 + WETH  -> PAIR_ADDR_B (deep pool: 32 WETH = $80,000 quote side, 40,000 TOKEN => $2.00/token, $160,000 liq -> WINNER)
        // [3] Sushi + USDC  -> PAIR_ADDR_C (valid pool: $20,000 USDC, 10,000 TOKEN => $2.00 -> runner-up)
        // [4] Sushi + USDT  -> zero address (no pool)
        // [5] Sushi + WETH  -> zero address (no pool)
        var step = 0
        val result = EvmOnChainDexPriceService.resolveWithMulticall(
            config = ethConfig,
            normalizedToken = normalizedToken,
            tokenDecimals = 18,
            eligibleQuotes = quotes,
        ) { _ ->
            step++
            when (step) {
                1 -> encodeAggregate3Response(
                    listOf(
                        Multicall3Result(true, addressWord(PAIR_ADDR_A)),
                        Multicall3Result(false, ByteArray(0)),
                        Multicall3Result(true, addressWord(PAIR_ADDR_B)),
                        Multicall3Result(true, addressWord(PAIR_ADDR_C)),
                        Multicall3Result(true, addressWord(ZERO_ADDR)),
                        Multicall3Result(true, addressWord(ZERO_ADDR)),
                    )
                )

                2 -> encodeAggregate3Response(
                    listOf(
                        // PAIR_ADDR_A (USDC): dust $10 USDC vs 1 token => $10 spoofed price, below $50 quote-side gate
                        Multicall3Result(true, addressWord(TOKEN_ADDR)),
                        Multicall3Result(
                            true,
                            encodeReservesPayload(
                                reserve0 = BigInteger.TEN.pow(18),
                                reserve1 = BigInteger("10").multiply(BigInteger.TEN.pow(6)),
                            ),
                        ),
                        // PAIR_ADDR_B (WETH @ $2,500): 32 WETH ($80,000) vs 40,000 token => $2.00, $160,000 total liq
                        Multicall3Result(true, addressWord(QUOTE_WETH)),
                        Multicall3Result(
                            true,
                            encodeReservesPayload(
                                reserve0 = BigInteger("32").multiply(BigInteger.TEN.pow(18)),
                                reserve1 = BigInteger("40000").multiply(BigInteger.TEN.pow(18)),
                            ),
                        ),
                        // PAIR_ADDR_C (USDC @ $1): $20,000 USDC vs 10,000 token => $2.00, $40,000 total liq
                        Multicall3Result(true, addressWord(TOKEN_ADDR)),
                        Multicall3Result(
                            true,
                            encodeReservesPayload(
                                reserve0 = BigInteger("10000").multiply(BigInteger.TEN.pow(18)),
                                reserve1 = BigInteger("20000").multiply(BigInteger.TEN.pow(6)),
                            ),
                        ),
                    )
                )

                else -> error("Unexpected multicall step $step")
            }
        }

        assertEquals(2, step)
        assertNotNull(result)
        assertEquals(0, BigDecimal("2").compareTo(result!!.usdPrice))
        assertNull(result.change24h)
        assertEquals(UnlistedTokenPriceRoute.OnChainDex, result.route)
        assertEquals(0, BigDecimal("160000").compareTo(result.liquidityUsd!!))
    }
}
