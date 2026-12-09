package io.horizontalsystems.walletkit.modules.unlistedprice

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import io.horizontalsystems.marketkit.models.BlockchainType
import io.horizontalsystems.walletkit.core.App
import io.horizontalsystems.walletkit.core.managers.requireSocksProxy
import io.horizontalsystems.walletkit.core.managers.unlistedprice.UnlistedTokenPriceResult
import io.horizontalsystems.walletkit.core.managers.unlistedprice.UnlistedTokenPriceRoute
import io.horizontalsystems.walletkit.modules.settings.privacy.tor.TorStatus
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.OkHttpClient
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.http.Body
import retrofit2.http.Header
import retrofit2.http.POST
import retrofit2.http.Url
import java.math.BigDecimal
import java.math.BigInteger
import java.math.MathContext
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Read-only EVM on-chain DEX spot USD price resolver for unlisted ERC-20 tokens.
 * Queries verified Uniswap V2-compatible factories and pairs in two Multicall3
 * `aggregate3` eth_call batches over the user's selected EVM HTTP RPC.
 */
class EvmOnChainDexPriceService(
    private val url: String,
    private val auth: String? = null,
    private val sourceUnchanged: () -> Boolean,
) {
    private val tor = App.torKitManager.isTorEnabled
    private val requestId = AtomicInteger(0)
    private val api by lazy {
        Retrofit.Builder()
            .baseUrl("https://localhost/")
            .addConverterFactory(GsonConverterFactory.create())
            .client(
                client.newBuilder()
                    .apply { if (tor) proxy(App.torKitManager.requireSocksProxy()) }
                    .build()
            )
            .build()
            .create(Api::class.java)
    }

    private fun checkRouting() {
        check(
            sourceUnchanged() &&
                App.torKitManager.isTorEnabled == tor &&
                (!tor || App.torKitManager.torStatusFlow.value == TorStatus.Connected)
        ) { "Network settings changed or unavailable" }
    }

    private suspend fun rpcCall(method: String, params: JsonArray = JsonArray()): JsonElement {
        currentCoroutineContext().ensureActive()
        checkRouting()
        val id = requestId.incrementAndGet()
        val response = api.call(
            url = url,
            auth = auth,
            body = JsonObject().apply {
                addProperty("jsonrpc", "2.0")
                addProperty("id", id)
                addProperty("method", method)
                add("params", params)
            },
        )
        currentCoroutineContext().ensureActive()
        checkRouting()
        val error = response.get("error")
        val responseId = response.get("id")?.takeIf { it.isJsonPrimitive }?.asString
        require((error == null || error.isJsonNull) && responseId == id.toString()) {
            "Invalid JSON-RPC response"
        }
        return requireNotNull(response.get("result")?.takeUnless { it.isJsonNull }) {
            "Missing JSON-RPC result"
        }
    }

    private suspend fun verifyChainId(expectedChainId: Long) {
        val result = rpcCall("eth_chainId")
        require(result.isJsonPrimitive && result.asJsonPrimitive.isString) { "Invalid eth_chainId result" }
        val chainHex = result.asString
        require(
            CHAIN_ID_REGEX.matches(chainHex) &&
                chainHex.drop(2).toBigInteger(16) == expectedChainId.toBigInteger()
        ) { "RPC chain ID mismatch" }
    }

    private suspend fun ethCallMulticall3(calldata: String): String {
        val params = JsonArray().apply {
            add(JsonObject().apply {
                addProperty("to", MULTICALL3_ADDRESS)
                addProperty("data", calldata)
            })
            add("latest")
        }
        val result = rpcCall("eth_call", params)
        require(result.isJsonPrimitive && result.asJsonPrimitive.isString) { "Invalid eth_call result" }
        return result.asString
    }

    suspend fun fetchUsdPrice(
        blockchainType: BlockchainType,
        chainId: Long,
        tokenAddress: String,
        tokenDecimals: Int,
        nativeUsdPrice: BigDecimal?,
    ): UnlistedTokenPriceResult? {
        val config = chainConfigs[blockchainType] ?: return null
        if (config.chainId != chainId) return null
        val normalizedToken = normalizeAddress(tokenAddress) ?: return null
        if (tokenDecimals !in 0..255) return null

        val eligibleQuotes = buildEligibleQuotes(config, normalizedToken, nativeUsdPrice)
        if (eligibleQuotes.isEmpty() || config.factories.isEmpty()) return null

        verifyChainId(config.chainId)

        return resolveWithMulticall(
            config = config,
            normalizedToken = normalizedToken,
            tokenDecimals = tokenDecimals,
            eligibleQuotes = eligibleQuotes,
            multicall = ::ethCallMulticall3,
        )
    }

    private interface Api {
        @POST
        suspend fun call(
            @Url url: String,
            @Header("Authorization") auth: String?,
            @Body body: JsonObject,
        ): JsonObject
    }

    data class QuoteTokenConfig(
        val symbol: String,
        val address: String,
        val decimals: Int,
        val isWrappedNative: Boolean = false,
    )

    data class ChainDexConfig(
        val chainId: Long,
        val factories: List<String>,
        val quotes: List<QuoteTokenConfig>,
    )

    data class ResolvedQuote(
        val quote: QuoteTokenConfig,
        val normalizedAddress: String,
        val usdPrice: BigDecimal,
    )

    data class Multicall3Call(
        val target: String,
        val allowFailure: Boolean = true,
        val callData: ByteArray,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Multicall3Call) return false
            return target == other.target &&
                allowFailure == other.allowFailure &&
                callData.contentEquals(other.callData)
        }

        override fun hashCode(): Int {
            var result = target.hashCode()
            result = 31 * result + allowFailure.hashCode()
            result = 31 * result + callData.contentHashCode()
            return result
        }
    }

    data class Multicall3Result(
        val success: Boolean,
        val returnData: ByteArray,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Multicall3Result) return false
            return success == other.success && returnData.contentEquals(other.returnData)
        }

        override fun hashCode(): Int {
            var result = success.hashCode()
            result = 31 * result + returnData.contentHashCode()
            return result
        }
    }

    data class PairReserves(
        val reserve0: BigInteger,
        val reserve1: BigInteger,
        val blockTimestampLast: Long,
    )

    data class PoolPriceCandidate(
        val spotPriceUsd: BigDecimal,
        val quoteSideLiquidityUsd: BigDecimal,
        val totalPoolLiquidityUsd: BigDecimal,
    )

    private data class PairQuery(
        val factory: String,
        val resolvedQuote: ResolvedQuote,
    )

    private data class DiscoveredPair(
        val pairAddress: String,
        val resolvedQuote: ResolvedQuote,
    )

    companion object {
        const val MULTICALL3_ADDRESS = "0xcA11bde05977b3631167028862bE2a173976CA11"

        internal const val SELECTOR_AGGREGATE3 = "82ad56cb"
        internal const val SELECTOR_GET_PAIR = "e6a43905"
        internal const val SELECTOR_TOKEN0 = "0dfe1681"
        internal const val SELECTOR_GET_RESERVES = "0902f1ac"

        // $50 quote side = $100 total pool liquidity, allowing genuine low-liquidity / new tokens
        // (e.g. $500 pools) while filtering out drained or dust pools.
        val MIN_QUOTE_SIDE_LIQUIDITY_USD: BigDecimal = BigDecimal("50")

        private val TWO = BigDecimal("2")
        private val MAX_UINT112 = BigInteger.ONE.shiftLeft(112).subtract(BigInteger.ONE)
        private val MAX_UINT32 = BigInteger.ONE.shiftLeft(32).subtract(BigInteger.ONE)
        private val ADDRESS_REGEX = Regex("^0x[0-9a-fA-F]{40}$")
        private val CHAIN_ID_REGEX = Regex("^0x[0-9a-fA-F]{1,16}$")

        private val SELECTOR_AGGREGATE3_BYTES = rawHexToBytes(SELECTOR_AGGREGATE3)
        private val SELECTOR_GET_PAIR_BYTES = rawHexToBytes(SELECTOR_GET_PAIR)
        private val SELECTOR_TOKEN0_BYTES = rawHexToBytes(SELECTOR_TOKEN0)
        private val SELECTOR_GET_RESERVES_BYTES = rawHexToBytes(SELECTOR_GET_RESERVES)

        private val client = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(12, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build()

        internal val chainConfigs: Map<BlockchainType, ChainDexConfig> = mapOf(
            BlockchainType.Ethereum to ChainDexConfig(
                chainId = 1L,
                factories = listOf(
                    "0x5C69bEe701ef814a2B6a3EDD4B1652CB9cc5aA6f", // Uniswap V2
                    "0xC0AEe478e3658e2610c5F7A4A2E1777cE9e4f2Ac", // SushiSwap V2
                ),
                quotes = listOf(
                    QuoteTokenConfig("USDC", "0xA0b86991c6218b36c1d19D4a2e9Eb0cE3606eB48", 6),
                    QuoteTokenConfig("USDT", "0xdAC17F958D2ee523a2206206994597C13D831ec7", 6),
                    QuoteTokenConfig("WETH", "0xC02aaA39b223FE8D0A0e5C4F27eAD9083C756Cc2", 18, isWrappedNative = true),
                ),
            ),
            BlockchainType.BinanceSmartChain to ChainDexConfig(
                chainId = 56L,
                factories = listOf(
                    "0xcA143Ce32Fe78f1f7019d7d551a6402fC5350c73", // PancakeSwap V2
                    "0x858E3312ed3A876947EA49d572A7C42DE08af7EE", // Biswap V2
                ),
                quotes = listOf(
                    QuoteTokenConfig("USDT", "0x55d398326f99059fF775485246999027B3197955", 18),
                    QuoteTokenConfig("USDC", "0x8AC76a51cc950d9822D68b83fE1Ad97B32Cd580d", 18),
                    QuoteTokenConfig("WBNB", "0xbb4CdB9CBd36B01bD1cBaEBF2De08d9173bc095c", 18, isWrappedNative = true),
                ),
            ),
            BlockchainType.Polygon to ChainDexConfig(
                chainId = 137L,
                factories = listOf(
                    "0x5757371414417b8C6CAad45bAeF941aBc7d3Ab32", // QuickSwap V2
                    "0xc35DADB65012eC5796536bD9864eD8773aBc74C4", // SushiSwap V2
                ),
                quotes = listOf(
                    QuoteTokenConfig("USDC.e", "0x2791Bca1f2de4661ED88A30C99A7a9449Aa84174", 6),
                    QuoteTokenConfig("USDC", "0x3c499c542cEF5E3811e1192ce70d8cC03d5c3359", 6),
                    QuoteTokenConfig("USDT", "0xc2132D05D31c914a87C6611C10748AEb04B58e8F", 6),
                    QuoteTokenConfig("WPOL", "0x0d500B1d8E8eF31E21C99d1Db9A6444d3ADf1270", 18, isWrappedNative = true),
                ),
            ),
            BlockchainType.Base to ChainDexConfig(
                chainId = 8453L,
                factories = listOf(
                    "0x8909Dc15e40173Ff4699343b6eB8132c65e18eC6", // Uniswap V2
                    "0xFDa619b6d20975be80A10332cD39b9a4b0FAa8BB", // BaseSwap
                ),
                quotes = listOf(
                    QuoteTokenConfig("USDC", "0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913", 6),
                    QuoteTokenConfig("WETH", "0x4200000000000000000000000000000000000006", 18, isWrappedNative = true),
                ),
            ),
            BlockchainType.ArbitrumOne to ChainDexConfig(
                chainId = 42161L,
                factories = listOf(
                    "0xf1D7CC64Fb4452F05c498126312eBE29f30Fbcf9", // Uniswap V2
                    "0xc35DADB65012eC5796536bD9864eD8773aBc74C4", // SushiSwap V2
                ),
                quotes = listOf(
                    QuoteTokenConfig("USDC", "0xaf88d065e77c8cC2239327C5EDb3A432268e5831", 6),
                    QuoteTokenConfig("USDT", "0xFd086bC7CD5C481DCC9C85ebE478A1C0b69FCbb9", 6),
                    QuoteTokenConfig("WETH", "0x82aF49447D8a07e3bd95BD0d56f35241523fBab1", 18, isWrappedNative = true),
                ),
            ),
            BlockchainType.Optimism to ChainDexConfig(
                chainId = 10L,
                factories = listOf(
                    "0x0c3c1c532F1e39EdF36BE9Fe0bE1410313E074Bf", // Uniswap V2
                ),
                quotes = listOf(
                    QuoteTokenConfig("USDC", "0x0b2C639c533813f4Aa9D7837CAf62653d097Ff85", 6),
                    QuoteTokenConfig("USDT", "0x94b008aA00579c1307B0EF2c499aD98a8ce58e58", 6),
                    QuoteTokenConfig("WETH", "0x4200000000000000000000000000000000000006", 18, isWrappedNative = true),
                ),
            ),
            BlockchainType.Avalanche to ChainDexConfig(
                chainId = 43114L,
                factories = listOf(
                    "0x9Ad6C38BE94206cA50bb0d90783181662f0Cfa10", // Trader Joe V1
                    "0xefa94DE7a4656D787667C749f7E1223D71E9FD88", // Pangolin
                ),
                quotes = listOf(
                    QuoteTokenConfig("USDC", "0xB97EF9Ef8734C71904D8002F8b6Bc66Dd9c48a6E", 6),
                    QuoteTokenConfig("USDT", "0x9702230A8Ea53601f5cD2dc00fDBc13d4dF4A8c7", 6),
                    QuoteTokenConfig("WAVAX", "0xB31f66AA3C1e785363F0875A1B74E27b85FD66c7", 18, isWrappedNative = true),
                ),
            ),
        )

        fun isSupported(blockchainType: BlockchainType): Boolean =
            chainConfigs.containsKey(blockchainType)

        internal fun normalizeAddress(address: String): String? {
            if (!ADDRESS_REGEX.matches(address)) return null
            if (address.drop(2).all { it == '0' }) return null
            return address.lowercase(Locale.ROOT)
        }

        internal fun buildEligibleQuotes(
            config: ChainDexConfig,
            normalizedTokenAddress: String,
            nativeUsdPrice: BigDecimal?,
        ): List<ResolvedQuote> = buildList {
            for (quote in config.quotes) {
                val normalizedQuote = normalizeAddress(quote.address) ?: continue
                if (normalizedQuote == normalizedTokenAddress) continue
                val usdPrice = if (quote.isWrappedNative) {
                    nativeUsdPrice?.takeIf { it > BigDecimal.ZERO } ?: continue
                } else {
                    BigDecimal.ONE
                }
                add(ResolvedQuote(quote = quote, normalizedAddress = normalizedQuote, usdPrice = usdPrice))
            }
        }

        internal suspend fun resolveWithMulticall(
            config: ChainDexConfig,
            normalizedToken: String,
            tokenDecimals: Int,
            eligibleQuotes: List<ResolvedQuote>,
            multicall: suspend (calldata: String) -> String,
        ): UnlistedTokenPriceResult? {
            // Step 1: Discover pairs via factory.getPair(token, quote)
            val pairQueries = buildList {
                for (factory in config.factories) {
                    for (quote in eligibleQuotes) {
                        add(PairQuery(factory = factory, resolvedQuote = quote))
                    }
                }
            }
            val step1Calls = pairQueries.map { query ->
                Multicall3Call(
                    target = query.factory,
                    allowFailure = true,
                    callData = encodeGetPair(normalizedToken, query.resolvedQuote.normalizedAddress),
                )
            }
            val step1Results = decodeAggregate3Results(multicall(encodeAggregate3(step1Calls)))
            require(step1Results.size == pairQueries.size) { "Unexpected Step 1 Multicall3 result count" }

            val seenPairs = HashSet<String>()
            val discoveredPairs = buildList {
                for (i in pairQueries.indices) {
                    val result = step1Results[i]
                    if (!result.success) continue
                    val pairAddress = decodePairAddress(result.returnData) ?: continue
                    if (seenPairs.add(pairAddress)) {
                        add(DiscoveredPair(pairAddress = pairAddress, resolvedQuote = pairQueries[i].resolvedQuote))
                    }
                }
            }
            if (discoveredPairs.isEmpty()) return null

            // Step 2: Fetch token0() and getReserves() for every discovered pair
            val step2Calls = buildList(discoveredPairs.size * 2) {
                for (pair in discoveredPairs) {
                    add(Multicall3Call(target = pair.pairAddress, allowFailure = true, callData = SELECTOR_TOKEN0_BYTES))
                    add(Multicall3Call(target = pair.pairAddress, allowFailure = true, callData = SELECTOR_GET_RESERVES_BYTES))
                }
            }
            val step2Results = decodeAggregate3Results(multicall(encodeAggregate3(step2Calls)))
            require(step2Results.size == discoveredPairs.size * 2) { "Unexpected Step 2 Multicall3 result count" }

            val candidates = buildList {
                for (i in discoveredPairs.indices) {
                    val pair = discoveredPairs[i]
                    val token0Result = step2Results[i * 2]
                    val reservesResult = step2Results[i * 2 + 1]
                    if (!token0Result.success || !reservesResult.success) continue

                    val token0 = decodeToken0(token0Result.returnData) ?: continue
                    val reserves = decodeReserves(reservesResult.returnData) ?: continue

                    val candidate = evaluatePoolCandidate(
                        tokenAddress = normalizedToken,
                        tokenDecimals = tokenDecimals,
                        quoteAddress = pair.resolvedQuote.normalizedAddress,
                        quoteDecimals = pair.resolvedQuote.quote.decimals,
                        quoteUsdPrice = pair.resolvedQuote.usdPrice,
                        token0Address = token0,
                        reserves = reserves,
                    )
                    if (candidate != null) {
                        add(candidate)
                    }
                }
            }

            return selectBestPoolPrice(candidates)
        }

        internal fun encodeGetPair(tokenA: String, tokenB: String): ByteArray {
            val wordA = addressToWord(tokenA)
            val wordB = addressToWord(tokenB)
            val out = ByteArray(4 + 32 + 32)
            System.arraycopy(SELECTOR_GET_PAIR_BYTES, 0, out, 0, 4)
            System.arraycopy(wordA, 0, out, 4, 32)
            System.arraycopy(wordB, 0, out, 36, 32)
            return out
        }

        internal fun encodeAggregate3(calls: List<Multicall3Call>): String {
            val encodedCalls = calls.map { encodeCall3Tuple(it) }
            val headBytes = calls.size * 32
            val tailBytes = encodedCalls.sumOf { it.size }
            val totalSize = 4 + 32 + 32 + headBytes + tailBytes
            val out = ByteArray(totalSize)

            System.arraycopy(SELECTOR_AGGREGATE3_BYTES, 0, out, 0, 4)
            // Offset to calls[] array from start of args = 0x20
            writeUint256Word(out, 4, 32)
            // Array length
            writeUint256Word(out, 36, calls.size)

            var elementOffset = headBytes
            var headPos = 68
            for (encoded in encodedCalls) {
                writeUint256Word(out, headPos, elementOffset)
                headPos += 32
                elementOffset += encoded.size
            }

            var tailPos = 68 + headBytes
            for (encoded in encodedCalls) {
                System.arraycopy(encoded, 0, out, tailPos, encoded.size)
                tailPos += encoded.size
            }

            return "0x" + bytesToHex(out)
        }

        private fun encodeCall3Tuple(call: Multicall3Call): ByteArray {
            val targetWord = addressToWord(call.target)
            val dataLen = call.callData.size
            val paddedDataLen = ((dataLen + 31) / 32) * 32
            val out = ByteArray(32 * 4 + paddedDataLen)

            System.arraycopy(targetWord, 0, out, 0, 32)
            writeUint256Word(out, 32, if (call.allowFailure) 1 else 0)
            // Offset to bytes callData within tuple = 0x60 (3 words)
            writeUint256Word(out, 64, 96)
            writeUint256Word(out, 96, dataLen)
            if (dataLen > 0) {
                System.arraycopy(call.callData, 0, out, 128, dataLen)
            }
            return out
        }

        internal fun decodeAggregate3Results(hex: String): List<Multicall3Result> {
            val bytes = hexToBytes(hex)
            require(bytes.size >= 64) { "Invalid aggregate3 response length" }

            val arrayOffset = readSafeInt(bytes, 0, bytes.size - 32)
            val count = readSafeInt(bytes, arrayOffset, (bytes.size - arrayOffset - 32) / 32)
            val elementsBase = arrayOffset + 32

            val results = ArrayList<Multicall3Result>(count)
            for (i in 0 until count) {
                val elemRelOffset = readSafeInt(bytes, elementsBase + i * 32, bytes.size - elementsBase)
                val elemStart = elementsBase + elemRelOffset
                require(elemStart + 64 <= bytes.size) { "Truncated aggregate3 result tuple" }

                val successFlag = readSafeInt(bytes, elemStart, 1)
                val dataRelOffset = readSafeInt(bytes, elemStart + 32, bytes.size - elemStart)
                val dataStart = elemStart + dataRelOffset
                require(dataStart >= elemStart + 64 && dataStart + 32 <= bytes.size) {
                    "Invalid aggregate3 returnData offset"
                }

                val dataLen = readSafeInt(bytes, dataStart, bytes.size - dataStart - 32)
                val returnData = bytes.copyOfRange(dataStart + 32, dataStart + 32 + dataLen)
                results.add(Multicall3Result(success = successFlag == 1, returnData = returnData))
            }
            return results
        }

        internal fun decodePairAddress(bytes: ByteArray): String? =
            decodeAddressWord(bytes)?.let(::normalizeAddress)

        internal fun decodeToken0(bytes: ByteArray): String? =
            decodePairAddress(bytes)

        internal fun decodeAddressWord(bytes: ByteArray): String? {
            if (bytes.size != 32) return null
            for (i in 0 until 12) {
                if (bytes[i] != 0.toByte()) return null
            }
            return "0x" + bytesToHex(bytes.copyOfRange(12, 32))
        }

        internal fun decodeReserves(bytes: ByteArray): PairReserves? {
            if (bytes.size != 96) return null
            val reserve0 = readUint256(bytes, 0)
            val reserve1 = readUint256(bytes, 32)
            val blockTimestampLast = readUint256(bytes, 64)
            if (reserve0 > MAX_UINT112 || reserve1 > MAX_UINT112 || blockTimestampLast > MAX_UINT32) {
                return null
            }
            return PairReserves(
                reserve0 = reserve0,
                reserve1 = reserve1,
                blockTimestampLast = blockTimestampLast.toLong(),
            )
        }

        internal fun evaluatePoolCandidate(
            tokenAddress: String,
            tokenDecimals: Int,
            quoteAddress: String,
            quoteDecimals: Int,
            quoteUsdPrice: BigDecimal,
            token0Address: String,
            reserves: PairReserves,
            minQuoteSideLiquidityUsd: BigDecimal = MIN_QUOTE_SIDE_LIQUIDITY_USD,
        ): PoolPriceCandidate? {
            if (tokenDecimals !in 0..255 || quoteDecimals !in 0..255) return null
            if (quoteUsdPrice <= BigDecimal.ZERO) return null

            val normalizedToken = normalizeAddress(tokenAddress) ?: return null
            val normalizedQuote = normalizeAddress(quoteAddress) ?: return null
            val normalizedToken0 = normalizeAddress(token0Address) ?: return null
            if (normalizedToken == normalizedQuote) return null

            val (reserveToken, reserveQuote) = when (normalizedToken0) {
                normalizedToken -> reserves.reserve0 to reserves.reserve1
                normalizedQuote -> reserves.reserve1 to reserves.reserve0
                else -> return null
            }

            if (reserveToken <= BigInteger.ZERO || reserveQuote <= BigInteger.ZERO) return null

            val quoteAmount = BigDecimal(reserveQuote, quoteDecimals)
            val tokenAmount = BigDecimal(reserveToken, tokenDecimals)
            val quoteSideLiquidityUsd = quoteAmount.multiply(quoteUsdPrice, MathContext.DECIMAL128)
            if (quoteSideLiquidityUsd < minQuoteSideLiquidityUsd) return null

            val totalPoolLiquidityUsd = quoteSideLiquidityUsd.multiply(TWO, MathContext.DECIMAL128)
            val spotPriceUsd = quoteSideLiquidityUsd.divide(tokenAmount, MathContext.DECIMAL128)
            if (spotPriceUsd <= BigDecimal.ZERO) return null

            return PoolPriceCandidate(
                spotPriceUsd = spotPriceUsd,
                quoteSideLiquidityUsd = quoteSideLiquidityUsd,
                totalPoolLiquidityUsd = totalPoolLiquidityUsd,
            )
        }

        internal fun selectBestPoolPrice(candidates: List<PoolPriceCandidate>): UnlistedTokenPriceResult? {
            val best = candidates.maxByOrNull { it.quoteSideLiquidityUsd } ?: return null
            return UnlistedTokenPriceResult(
                usdPrice = best.spotPriceUsd,
                change24h = null,
                route = UnlistedTokenPriceRoute.OnChainDex,
                liquidityUsd = best.totalPoolLiquidityUsd,
            )
        }

        private fun addressToWord(address: String): ByteArray {
            val normalized = normalizeAddress(address)
                ?: throw IllegalArgumentException("Invalid non-zero EVM address: $address")
            val raw = rawHexToBytes(normalized.drop(2))
            val word = ByteArray(32)
            System.arraycopy(raw, 0, word, 12, 20)
            return word
        }

        private fun writeUint256Word(target: ByteArray, offset: Int, value: Int) {
            require(value >= 0) { "Negative uint256 value: $value" }
            target[offset + 28] = ((value ushr 24) and 0xFF).toByte()
            target[offset + 29] = ((value ushr 16) and 0xFF).toByte()
            target[offset + 30] = ((value ushr 8) and 0xFF).toByte()
            target[offset + 31] = (value and 0xFF).toByte()
        }

        private fun readUint256(bytes: ByteArray, offset: Int): BigInteger {
            require(offset >= 0 && offset + 32 <= bytes.size) { "Out-of-bounds uint256 read" }
            return BigInteger(1, bytes.copyOfRange(offset, offset + 32))
        }

        private fun readSafeInt(bytes: ByteArray, offset: Int, maxValue: Int): Int {
            require(maxValue >= 0) { "Invalid maxValue: $maxValue" }
            val value = readUint256(bytes, offset)
            require(value <= BigInteger.valueOf(maxValue.toLong())) {
                "ABI integer out of bounds: $value > $maxValue"
            }
            return value.toInt()
        }

        internal fun hexToBytes(hex: String): ByteArray {
            require(hex.startsWith("0x")) { "Hex value must start with 0x" }
            return rawHexToBytes(hex.substring(2))
        }

        private fun rawHexToBytes(rawHex: String): ByteArray {
            require(rawHex.length % 2 == 0) { "Hex value must have even length" }
            val out = ByteArray(rawHex.length / 2)
            for (i in out.indices) {
                val hi = hexNibble(rawHex[i * 2])
                val lo = hexNibble(rawHex[i * 2 + 1])
                out[i] = ((hi shl 4) or lo).toByte()
            }
            return out
        }

        private fun hexNibble(ch: Char): Int = when (ch) {
            in '0'..'9' -> ch - '0'
            in 'a'..'f' -> ch - 'a' + 10
            in 'A'..'F' -> ch - 'A' + 10
            else -> throw IllegalArgumentException("Invalid hex character: $ch")
        }

        private fun bytesToHex(bytes: ByteArray): String {
            val hexChars = "0123456789abcdef"
            val out = CharArray(bytes.size * 2)
            for (i in bytes.indices) {
                val v = bytes[i].toInt() and 0xFF
                out[i * 2] = hexChars[v ushr 4]
                out[i * 2 + 1] = hexChars[v and 0x0F]
            }
            return String(out)
        }
    }
}
