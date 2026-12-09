package io.horizontalsystems.walletkit.core.managers.unlistedprice

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.horizontalsystems.marketkit.models.BlockchainType
import io.horizontalsystems.marketkit.models.Token
import io.horizontalsystems.marketkit.models.TokenQuery
import io.horizontalsystems.marketkit.models.TokenType
import io.horizontalsystems.walletkit.core.isEvm
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.math.BigDecimal
import java.net.InetSocketAddress
import java.net.Proxy
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

/**
 * Privacy-isolated HTTP client for fetching prices of unlisted custom tokens strictly over Tor.
 *
 * Isolation guarantees:
 * - Fail-closed proxy validation: only accepts an explicit HTTP CONNECT proxy on 127.0.0.1 with a
 *   valid non-blocked port (2..65535). Never falls back to DIRECT, system ProxySelector, or clearnet.
 * - Remote DNS resolution: OkHttp tunnels HTTPS over the explicit HTTP CONNECT proxy, so the target
 *   hostname is resolved by Tor rather than the local resolver.
 * - No socket reuse across tokens: each lookup uses a zero-idle [ConnectionPool].
 *   Tor is configured with `HTTPTunnelPort auto IsolateDestAddr IsolateSOCKSAuth`; `IsolateDestAddr`
 *   separates circuits by destination host, `ConnectionPool(0, ...)` prevents socket reuse across
 *   tokens, and [UnlistedTokenPriceManager] serializes lookups with random jitter between sequential
 *   single-token queries. (OkHttp 4 only invokes `proxyAuthenticator` after HTTP 407, which Tor's
 *   HTTPTunnelPort does not emit, so stream separation relies on zero connection pooling, destination
 *   isolation, and serialized jittered single-token calls.)
 * - Zero portfolio correlation: every HTTP request queries exactly ONE token contract/mint address
 *   and never sends wallet addresses, balances, account IDs, or app-identifying User-Agent headers.
 */
class TorUnlistedPriceClient(
    private val baseClient: OkHttpClient = OkHttpClient(),
) {

    suspend fun fetchPrice(
        proxy: Proxy?,
        route: UnlistedTokenPriceRoute,
        token: Token,
        nowMillis: Long = System.currentTimeMillis(),
    ): UnlistedTokenPriceResult? = fetchPrice(proxy, route, token.tokenQuery, nowMillis)

    suspend fun fetchPrice(
        proxy: Proxy?,
        route: UnlistedTokenPriceRoute,
        tokenQuery: TokenQuery,
        nowMillis: Long = System.currentTimeMillis(),
    ): UnlistedTokenPriceResult? {
        val validatedProxy = requireValidTorProxy(proxy)
        val tokenAddress = extractTokenAddress(tokenQuery) ?: return null
        val blockchainType = tokenQuery.blockchainType

        val request = buildSingleTokenRequest(route, blockchainType, tokenAddress) ?: return null
        val body = executeOverTor(validatedProxy, request) ?: return null

        return when (route) {
            UnlistedTokenPriceRoute.DexScreenerTor ->
                parseDexScreener(body, blockchainType, tokenAddress, nowMillis)
            UnlistedTokenPriceRoute.GeckoTerminalTor ->
                parseGeckoTerminal(body, blockchainType, tokenAddress, nowMillis)
            UnlistedTokenPriceRoute.DefiLlamaTor ->
                parseDefiLlama(body, blockchainType, tokenAddress, nowMillis)
            UnlistedTokenPriceRoute.Auto,
            UnlistedTokenPriceRoute.OnChainDex,
            UnlistedTokenPriceRoute.Off -> null
        }
    }

    private suspend fun executeOverTor(proxy: Proxy, request: Request): String? =
        withContext(Dispatchers.IO) {
            // Fresh isolated client per single-token lookup: overrides system ProxySelector and
            // disables connection pooling, redirects, retries, and disk caching.
            val client = baseClient.newBuilder()
                .proxy(proxy)
                .connectionPool(ConnectionPool(0, 1, TimeUnit.MILLISECONDS))
                .followRedirects(false)
                .followSslRedirects(false)
                .retryOnConnectionFailure(false)
                .cache(null)
                .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .writeTimeout(WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .build()

            try {
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@withContext null
                    val body = response.body ?: return@withContext null
                    val source = body.source()
                    // Cap response reads so a malformed or hostile endpoint cannot exhaust memory.
                    if (source.request(MAX_RESPONSE_BYTES + 1)) {
                        return@withContext null
                    }
                    source.buffer.readString(StandardCharsets.UTF_8)
                }
            } catch (_: IOException) {
                null
            } finally {
                client.connectionPool.evictAll()
            }
        }

    companion object {
        private const val LOOPBACK_HOST = "127.0.0.1"
        private const val NEUTRAL_USER_AGENT = "Mozilla/5.0"
        private const val GECKO_TERMINAL_ACCEPT = "application/json;version=20230302"
        private const val CONNECT_TIMEOUT_SECONDS = 25L
        private const val READ_TIMEOUT_SECONDS = 25L
        private const val WRITE_TIMEOUT_SECONDS = 25L
        private const val CALL_TIMEOUT_SECONDS = 35L
        private const val MAX_RESPONSE_BYTES = 1_048_576L // 1 MiB

        // Allow genuine low-liquidity / newly launched tokens (e.g. $500 pools) while filtering
        // out drained or near-empty pools (< $100 total liquidity).
        internal val MIN_LIQUIDITY_USD: BigDecimal = BigDecimal("100")
        internal const val MIN_DEFILLAMA_CONFIDENCE: Double = 0.5

        internal fun isValidTorProxy(proxy: Proxy?): Boolean {
            if (proxy == null || proxy.type() != Proxy.Type.HTTP) return false
            val address = proxy.address() as? InetSocketAddress ?: return false
            if (address.hostString != LOOPBACK_HOST) return false
            return address.port in 2..65535
        }

        internal fun requireValidTorProxy(proxy: Proxy?): Proxy {
            require(isValidTorProxy(proxy)) {
                "Tor unlisted price requests require an explicit HTTP proxy on 127.0.0.1:2..65535"
            }
            return proxy!!
        }

        internal fun extractTokenAddress(tokenQuery: TokenQuery): String? {
            val raw = when (val type = tokenQuery.tokenType) {
                is TokenType.Eip20 -> type.address
                is TokenType.Spl -> type.address
                is TokenType.Jetton -> type.address
                is TokenType.Nep141 -> type.contractId
                else -> null
            }?.trim() ?: return null

            if (raw.isEmpty() || raw.any { it.isWhitespace() || it.isISOControl() }) {
                return null
            }
            return raw
        }

        internal fun dexScreenerChainId(blockchainType: BlockchainType): String? = when (blockchainType) {
            BlockchainType.Ethereum -> "ethereum"
            BlockchainType.BinanceSmartChain -> "bsc"
            BlockchainType.Polygon -> "polygon"
            BlockchainType.ArbitrumOne -> "arbitrum"
            BlockchainType.Optimism -> "optimism"
            BlockchainType.Base -> "base"
            BlockchainType.Avalanche -> "avalanche"
            BlockchainType.Fantom -> "fantom"
            BlockchainType.Gnosis -> "gnosis"
            BlockchainType.ZkSync -> "zksync"
            BlockchainType.Solana -> "solana"
            BlockchainType.Tron -> "tron"
            BlockchainType.Ton -> "ton"
            BlockchainType.Near -> "near"
            else -> null
        }

        internal fun geckoTerminalNetworkId(blockchainType: BlockchainType): String? = when (blockchainType) {
            BlockchainType.Ethereum -> "eth"
            BlockchainType.BinanceSmartChain -> "bsc"
            BlockchainType.Polygon -> "polygon_pos"
            BlockchainType.ArbitrumOne -> "arbitrum"
            BlockchainType.Optimism -> "optimism"
            BlockchainType.Base -> "base"
            BlockchainType.Avalanche -> "avax"
            BlockchainType.Fantom -> "ftm"
            BlockchainType.Gnosis -> "xdai"
            BlockchainType.ZkSync -> "zksync"
            BlockchainType.Solana -> "solana"
            BlockchainType.Tron -> "tron"
            BlockchainType.Ton -> "ton"
            BlockchainType.Near -> "near"
            else -> null
        }

        internal fun defiLlamaChainId(blockchainType: BlockchainType): String? = when (blockchainType) {
            BlockchainType.Ethereum -> "ethereum"
            BlockchainType.BinanceSmartChain -> "bsc"
            BlockchainType.Polygon -> "polygon"
            BlockchainType.ArbitrumOne -> "arbitrum"
            BlockchainType.Optimism -> "optimism"
            BlockchainType.Base -> "base"
            BlockchainType.Avalanche -> "avax"
            BlockchainType.Fantom -> "fantom"
            BlockchainType.Gnosis -> "xdai"
            BlockchainType.ZkSync -> "era"
            BlockchainType.Solana -> "solana"
            BlockchainType.Tron -> "tron"
            BlockchainType.Ton -> "ton"
            BlockchainType.Near -> "near"
            else -> null
        }

        internal fun buildSingleTokenRequest(
            route: UnlistedTokenPriceRoute,
            blockchainType: BlockchainType,
            tokenAddress: String,
        ): Request? {
            if (tokenAddress.isBlank() || tokenAddress.any { it.isWhitespace() || it.isISOControl() }) {
                return null
            }

            return when (route) {
                UnlistedTokenPriceRoute.DexScreenerTor -> {
                    dexScreenerChainId(blockchainType) ?: return null
                    val url = HttpUrl.Builder()
                        .scheme("https")
                        .host("api.dexscreener.com")
                        .addPathSegment("latest")
                        .addPathSegment("dex")
                        .addPathSegment("tokens")
                        .addPathSegment(tokenAddress)
                        .build()
                    Request.Builder()
                        .url(url)
                        .header("User-Agent", NEUTRAL_USER_AGENT)
                        .header("Accept", "application/json")
                        .get()
                        .build()
                }

                UnlistedTokenPriceRoute.GeckoTerminalTor -> {
                    val network = geckoTerminalNetworkId(blockchainType) ?: return null
                    val url = HttpUrl.Builder()
                        .scheme("https")
                        .host("api.geckoterminal.com")
                        .addPathSegment("api")
                        .addPathSegment("v2")
                        .addPathSegment("networks")
                        .addPathSegment(network)
                        .addPathSegment("tokens")
                        .addPathSegment(tokenAddress)
                        .addQueryParameter("include", "top_pools")
                        .build()
                    Request.Builder()
                        .url(url)
                        .header("User-Agent", NEUTRAL_USER_AGENT)
                        .header("Accept", GECKO_TERMINAL_ACCEPT)
                        .get()
                        .build()
                }

                UnlistedTokenPriceRoute.DefiLlamaTor -> {
                    val chain = defiLlamaChainId(blockchainType) ?: return null
                    val url = HttpUrl.Builder()
                        .scheme("https")
                        .host("coins.llama.fi")
                        .addPathSegment("prices")
                        .addPathSegment("current")
                        .addPathSegment("$chain:$tokenAddress")
                        .build()
                    Request.Builder()
                        .url(url)
                        .header("User-Agent", NEUTRAL_USER_AGENT)
                        .header("Accept", "application/json")
                        .get()
                        .build()
                }

                UnlistedTokenPriceRoute.Auto,
                UnlistedTokenPriceRoute.OnChainDex,
                UnlistedTokenPriceRoute.Off -> null
            }
        }

        internal fun parseDexScreener(
            json: String,
            blockchainType: BlockchainType,
            tokenAddress: String,
            fetchedAtMillis: Long = System.currentTimeMillis(),
        ): UnlistedTokenPriceResult? {
            val expectedChain = dexScreenerChainId(blockchainType) ?: return null
            val root = parseJsonObject(json) ?: return null
            val pairs = root.get("pairs")?.takeIf { it.isJsonArray }?.asJsonArray ?: return null

            var bestPrice: BigDecimal? = null
            var bestLiquidity: BigDecimal? = null
            var bestChange24h: BigDecimal? = null

            for (element in pairs) {
                val pair = element?.takeIf { it.isJsonObject }?.asJsonObject ?: continue

                val chainId = pair.getNonBlankString("chainId") ?: continue
                if (!chainId.equals(expectedChain, ignoreCase = true)) continue

                val baseToken = pair.getObject("baseToken") ?: continue
                val baseAddress = baseToken.getNonBlankString("address") ?: continue
                if (!addressesMatch(blockchainType, baseAddress, tokenAddress)) continue

                val liquidityUsd = pair.getObject("liquidity")
                    ?.let { parseFiniteBigDecimal(it.get("usd")) }
                    ?: continue
                if (liquidityUsd < MIN_LIQUIDITY_USD) continue

                val priceUsd = parsePositiveFiniteBigDecimal(pair.get("priceUsd")) ?: continue
                val change24h = pair.getObject("priceChange")
                    ?.let { parseFiniteBigDecimal(it.get("h24")) }

                if (bestLiquidity == null || liquidityUsd > bestLiquidity) {
                    bestLiquidity = liquidityUsd
                    bestPrice = priceUsd
                    bestChange24h = change24h
                }
            }

            val finalPrice = bestPrice ?: return null
            return UnlistedTokenPriceResult(
                usdPrice = finalPrice,
                change24h = bestChange24h,
                route = UnlistedTokenPriceRoute.DexScreenerTor,
                liquidityUsd = bestLiquidity,
                fetchedAtMillis = fetchedAtMillis,
            )
        }

        internal fun parseGeckoTerminal(
            json: String,
            blockchainType: BlockchainType,
            tokenAddress: String,
            fetchedAtMillis: Long = System.currentTimeMillis(),
        ): UnlistedTokenPriceResult? {
            geckoTerminalNetworkId(blockchainType) ?: return null
            val root = parseJsonObject(json) ?: return null
            val data = root.getObject("data") ?: return null
            val attributes = data.getObject("attributes") ?: return null

            val returnedAddress = attributes.getNonBlankString("address") ?: return null
            if (!addressesMatch(blockchainType, returnedAddress, tokenAddress)) return null

            val priceUsd = parsePositiveFiniteBigDecimal(attributes.get("price_usd")) ?: return null

            val included = root.get("included")?.takeIf { it.isJsonArray }?.asJsonArray ?: return null

            var maxReserveUsd: BigDecimal? = null
            var deepestPoolChange24h: BigDecimal? = null

            for (element in included) {
                val item = element?.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                if (item.getNonBlankString("type") != "pool") continue

                val poolAttrs = item.getObject("attributes") ?: continue
                val reserveUsd = parseFiniteBigDecimal(poolAttrs.get("reserve_in_usd")) ?: continue
                if (reserveUsd < BigDecimal.ZERO) continue

                if (maxReserveUsd == null || reserveUsd > maxReserveUsd) {
                    maxReserveUsd = reserveUsd
                    deepestPoolChange24h = poolAttrs.getObject("price_change_percentage")
                        ?.let { parseFiniteBigDecimal(it.get("h24")) }
                }
            }

            val qualifiedReserve = maxReserveUsd?.takeIf { it >= MIN_LIQUIDITY_USD } ?: return null

            return UnlistedTokenPriceResult(
                usdPrice = priceUsd,
                change24h = deepestPoolChange24h,
                route = UnlistedTokenPriceRoute.GeckoTerminalTor,
                liquidityUsd = qualifiedReserve,
                fetchedAtMillis = fetchedAtMillis,
            )
        }

        internal fun parseDefiLlama(
            json: String,
            blockchainType: BlockchainType,
            tokenAddress: String,
            fetchedAtMillis: Long = System.currentTimeMillis(),
        ): UnlistedTokenPriceResult? {
            val chain = defiLlamaChainId(blockchainType) ?: return null
            val root = parseJsonObject(json) ?: return null
            val coins = root.getObject("coins") ?: return null

            val expectedKey = "$chain:$tokenAddress"
            val entryElement = if (blockchainType.isEvm) {
                coins.entrySet().firstOrNull { it.key.equals(expectedKey, ignoreCase = true) }?.value
            } else {
                coins.get(expectedKey)
            }
            val entry = entryElement?.takeIf { it.isJsonObject }?.asJsonObject ?: return null

            val confidence = parseFiniteDouble(entry.get("confidence")) ?: return null
            if (confidence < MIN_DEFILLAMA_CONFIDENCE) return null

            val priceUsd = parsePositiveFiniteBigDecimal(entry.get("price")) ?: return null

            return UnlistedTokenPriceResult(
                usdPrice = priceUsd,
                change24h = null,
                route = UnlistedTokenPriceRoute.DefiLlamaTor,
                liquidityUsd = null,
                fetchedAtMillis = fetchedAtMillis,
            )
        }

        private fun addressesMatch(
            blockchainType: BlockchainType,
            actual: String,
            expected: String,
        ): Boolean = actual.trim().equals(expected.trim(), ignoreCase = blockchainType.isEvm)

        private fun parseJsonObject(json: String): JsonObject? {
            if (json.isBlank()) return null
            return try {
                val parsed = JsonParser.parseString(json)
                parsed.takeIf { it.isJsonObject }?.asJsonObject
            } catch (_: Throwable) {
                null
            }
        }

        private fun JsonObject.getObject(key: String): JsonObject? =
            get(key)?.takeIf { it.isJsonObject }?.asJsonObject

        private fun JsonObject.getNonBlankString(key: String): String? {
            val element = get(key) ?: return null
            if (!element.isJsonPrimitive || !element.asJsonPrimitive.isString) return null
            return element.asString.trim().takeIf { it.isNotEmpty() }
        }

        private fun parseFiniteDouble(element: JsonElement?): Double? {
            if (element == null || element.isJsonNull || !element.isJsonPrimitive) return null
            val primitive = element.asJsonPrimitive
            if (primitive.isBoolean) return null
            val raw = primitive.asString.trim()
            if (raw.isEmpty()) return null
            val value = raw.toDoubleOrNull() ?: return null
            return value.takeIf { it.isFinite() }
        }

        private fun parseFiniteBigDecimal(element: JsonElement?): BigDecimal? {
            if (element == null || element.isJsonNull || !element.isJsonPrimitive) return null
            val primitive = element.asJsonPrimitive
            if (primitive.isBoolean) return null
            val raw = primitive.asString.trim()
            if (raw.isEmpty()) return null
            // Reject NaN, Infinity, and absurdly large exponents before BigDecimal parsing.
            val asDouble = raw.toDoubleOrNull() ?: return null
            if (!asDouble.isFinite()) return null
            return try {
                BigDecimal(raw)
            } catch (_: NumberFormatException) {
                null
            }
        }

        private fun parsePositiveFiniteBigDecimal(element: JsonElement?): BigDecimal? =
            parseFiniteBigDecimal(element)?.takeIf { it > BigDecimal.ZERO }
    }
}
