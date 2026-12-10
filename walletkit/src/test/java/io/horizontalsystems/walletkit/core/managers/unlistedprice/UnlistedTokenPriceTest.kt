package io.horizontalsystems.walletkit.core.managers.unlistedprice

import io.horizontalsystems.marketkit.models.Blockchain
import io.horizontalsystems.marketkit.models.BlockchainType
import io.horizontalsystems.marketkit.models.Coin
import io.horizontalsystems.marketkit.models.Token
import io.horizontalsystems.marketkit.models.TokenQuery
import io.horizontalsystems.marketkit.models.TokenType
import io.horizontalsystems.walletkit.core.ILocalStorage
import io.horizontalsystems.walletkit.core.ITorManager
import io.horizontalsystems.walletkit.core.customCoinUid
import io.horizontalsystems.walletkit.core.managers.TorManager
import io.horizontalsystems.walletkit.modules.settings.privacy.tor.TorStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy as ReflectProxy
import java.math.BigDecimal
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class UnlistedTokenPriceTest {

    private val evmAddress = "0xAbCdEf0123456789aBcDeF0123456789AbCdEf01"
    private val solanaMint = "So11111111111111111111111111111111111111112"
    private val evmQuery = TokenQuery(BlockchainType.Ethereum, TokenType.Eip20(evmAddress))
    private val solanaQuery = TokenQuery(BlockchainType.Solana, TokenType.Spl(solanaMint))
    private val evmCustomUid = evmQuery.customCoinUid
    private val solanaCustomUid = solanaQuery.customCoinUid
    private val validProxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 8118))

    private fun testToken(query: TokenQuery = evmQuery, decimals: Int = 18): Token = Token(
        coin = Coin(uid = query.customCoinUid, name = "Custom Token", code = "CTK"),
        blockchain = Blockchain(type = query.blockchainType, name = "TestChain", eip3091url = null),
        type = query.tokenType,
        decimals = decimals,
    )

    private class FakeSettingsHolder(
        initialRoute: UnlistedTokenPriceRoute = UnlistedTokenPriceRoute.Auto,
        initialTorMode: UnlistedPriceTorMode = UnlistedPriceTorMode.OnDemand,
    ) {
        val routeFlow = MutableStateFlow(initialRoute)
        val torModeFlow = MutableStateFlow(initialTorMode)

        var route: UnlistedTokenPriceRoute
            get() = routeFlow.value
            set(value) {
                routeFlow.value = value
            }

        var torMode: UnlistedPriceTorMode
            get() = torModeFlow.value
            set(value) {
                torModeFlow.value = value
            }

        val storage: ILocalStorage = ReflectProxy.newProxyInstance(
            ILocalStorage::class.java.classLoader,
            arrayOf(ILocalStorage::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "getUnlistedTokenPriceRoute" -> routeFlow.value
                "setUnlistedTokenPriceRoute" -> {
                    routeFlow.value = args[0] as UnlistedTokenPriceRoute
                    Unit
                }
                "getUnlistedTokenPriceRouteFlow" -> routeFlow
                "getUnlistedPriceTorMode" -> torModeFlow.value
                "setUnlistedPriceTorMode" -> {
                    torModeFlow.value = args[0] as UnlistedPriceTorMode
                    Unit
                }
                "getUnlistedPriceTorModeFlow" -> torModeFlow
                "equals" -> proxy === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "FakeLocalStorage"
                else -> throw UnsupportedOperationException("Unexpected ILocalStorage call: ${method.name}")
            }
        } as ILocalStorage
    }

    private class FakeTorManager(
        override var isTorEnabled: Boolean = false,
        initialTorStatus: TorStatus = TorStatus.Closed,
        initialPriceTorStatus: TorStatus = TorStatus.Closed,
        var proxy: Proxy? = null,
        var onEnsureAuxiliaryStarted: (() -> Unit)? = null,
    ) : ITorManager {
        override val torStatusFlow = MutableStateFlow(initialTorStatus)
        override val priceTorStatusFlow = MutableStateFlow(initialPriceTorStatus)
        override val bootstrapProgressFlow = MutableStateFlow<Int?>(null)

        val ensureAuxiliaryStartCalls = AtomicInteger(0)
        val stopAuxiliaryCalls = AtomicInteger(0)

        override fun start() = Unit
        override suspend fun stop(): Boolean = true
        override fun setTorAsEnabled() { isTorEnabled = true }
        override fun setTorAsDisabled() { isTorEnabled = false }
        override suspend fun newCircuits() = Unit

        override fun ensureAuxiliaryTorStarted() {
            ensureAuxiliaryStartCalls.incrementAndGet()
            onEnsureAuxiliaryStarted?.invoke()
        }

        override fun stopAuxiliaryTor() {
            stopAuxiliaryCalls.incrementAndGet()
        }

        override fun priceHttpProxy(): Proxy? = proxy
    }

    // -------------------------------------------------------------------------
    // 1. TorUnlistedPriceClient: Proxy Guard & Request Building
    // -------------------------------------------------------------------------

    @Test
    fun `proxy guard accepts only explicit loopback HTTP proxy on valid port`() {
        assertTrue(TorUnlistedPriceClient.isValidTorProxy(validProxy))
        assertTrue(
            TorUnlistedPriceClient.isValidTorProxy(
                Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("127.0.0.1", 2))
            )
        )
        assertTrue(
            TorUnlistedPriceClient.isValidTorProxy(
                Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("127.0.0.1", 65535))
            )
        )

        val invalidProxies = listOf(
            null,
            Proxy.NO_PROXY,
            Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", 9050)),
            Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("192.0.2.1", 8118)),
            Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("localhost", 8118)),
            Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("0.0.0.0", 8118)),
            Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("127.0.0.1", 0)),
            Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("127.0.0.1", 1)),
        )

        for (badProxy in invalidProxies) {
            assertFalse("Expected rejection for $badProxy", TorUnlistedPriceClient.isValidTorProxy(badProxy))
            assertThrows(IllegalArgumentException::class.java) {
                TorUnlistedPriceClient.requireValidTorProxy(badProxy)
            }
        }
    }

    @Test
    fun `fetchPrice fails closed immediately when given invalid proxy`() = runBlocking {
        val client = TorUnlistedPriceClient()
        var threw = false
        try {
            client.fetchPrice(Proxy.NO_PROXY, UnlistedTokenPriceRoute.DexScreenerTor, evmQuery)
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue("Expected fail-closed IllegalArgumentException for DIRECT proxy", threw)
    }

    @Test
    fun `single token request builder constructs exact per-provider URLs and headers`() {
        val dexReq = TorUnlistedPriceClient.buildSingleTokenRequest(
            UnlistedTokenPriceRoute.DexScreenerTor,
            BlockchainType.Ethereum,
            evmAddress,
        )
        assertNotNull(dexReq)
        assertEquals("https://api.dexscreener.com/latest/dex/tokens/$evmAddress", dexReq!!.url.toString())
        assertEquals("Mozilla/5.0", dexReq.header("User-Agent"))

        val geckoReq = TorUnlistedPriceClient.buildSingleTokenRequest(
            UnlistedTokenPriceRoute.GeckoTerminalTor,
            BlockchainType.Polygon,
            evmAddress,
        )
        assertNotNull(geckoReq)
        assertEquals(
            "https://api.geckoterminal.com/api/v2/networks/polygon_pos/tokens/$evmAddress?include=top_pools",
            geckoReq!!.url.toString(),
        )
        assertEquals("application/json;version=20230302", geckoReq.header("Accept"))

        val llamaReq = TorUnlistedPriceClient.buildSingleTokenRequest(
            UnlistedTokenPriceRoute.DefiLlamaTor,
            BlockchainType.ZkSync,
            evmAddress,
        )
        assertNotNull(llamaReq)
        assertEquals(
            "https://coins.llama.fi/prices/current/era:$evmAddress",
            llamaReq!!.url.toString(),
        )

        // Blank or whitespace-injected addresses are rejected
        assertNull(
            TorUnlistedPriceClient.buildSingleTokenRequest(
                UnlistedTokenPriceRoute.DexScreenerTor,
                BlockchainType.Ethereum,
                "0x123 0x456",
            )
        )
    }

    // -------------------------------------------------------------------------
    // 2. TorUnlistedPriceClient: DexScreener Parser
    // -------------------------------------------------------------------------

    @Test
    fun `dexscreener parser selects highest liquidity matching pair and ignores mismatched chains`() {
        val json = """
            {
              "pairs": [
                {
                  "chainId": "bsc",
                  "baseToken": { "address": "$evmAddress" },
                  "priceUsd": "999.99",
                  "liquidity": { "usd": 9000000 },
                  "priceChange": { "h24": 50.0 }
                },
                {
                  "chainId": "ethereum",
                  "baseToken": { "address": "${evmAddress.lowercase()}" },
                  "priceUsd": "1.25",
                  "liquidity": { "usd": 12000.5 },
                  "priceChange": { "h24": -2.5 }
                },
                {
                  "chainId": "ethereum",
                  "baseToken": { "address": "${evmAddress.uppercase()}" },
                  "priceUsd": "1.42",
                  "liquidity": { "usd": 85000.0 },
                  "priceChange": { "h24": 4.75 }
                },
                {
                  "chainId": "ethereum",
                  "baseToken": { "address": "0x000000000000000000000000000000000000dead" },
                  "priceUsd": "9999.0",
                  "liquidity": { "usd": 9999999.0 }
                }
              ]
            }
        """.trimIndent()

        val result = TorUnlistedPriceClient.parseDexScreener(
            json = json,
            blockchainType = BlockchainType.Ethereum,
            tokenAddress = evmAddress,
            fetchedAtMillis = 1_700_000_000_000L,
        )

        assertNotNull(result)
        assertEquals(0, BigDecimal("1.42").compareTo(result!!.usdPrice))
        assertEquals(0, BigDecimal("4.75").compareTo(result.change24h!!))
        assertEquals(0, BigDecimal("85000.0").compareTo(result.liquidityUsd!!))
        assertEquals(UnlistedTokenPriceRoute.DexScreenerTor, result.route)
        assertEquals(1_700_000_000_000L, result.fetchedAtMillis)
    }

    @Test
    fun `dexscreener parser enforces 100 USD liquidity floor, accepts 500 USD pools, and checks Solana case`() {
        val dustLiquidityJson = """
            {
              "pairs": [
                {
                  "chainId": "ethereum",
                  "baseToken": { "address": "$evmAddress" },
                  "priceUsd": "2.00",
                  "liquidity": { "usd": 99.99 }
                }
              ]
            }
        """.trimIndent()
        assertNull(
            TorUnlistedPriceClient.parseDexScreener(dustLiquidityJson, BlockchainType.Ethereum, evmAddress)
        )

        val smallGenuinePoolJson = """
            {
              "pairs": [
                {
                  "chainId": "ethereum",
                  "baseToken": { "address": "$evmAddress" },
                  "priceUsd": "0.025",
                  "liquidity": { "usd": 500.0 }
                }
              ]
            }
        """.trimIndent()
        val smallResult = TorUnlistedPriceClient.parseDexScreener(smallGenuinePoolJson, BlockchainType.Ethereum, evmAddress)
        assertNotNull(smallResult)
        assertEquals(0, BigDecimal("0.025").compareTo(smallResult!!.usdPrice))
        assertEquals(0, BigDecimal("500.0").compareTo(smallResult.liquidityUsd!!))

        // Solana mints must match exact case
        val wrongCaseSolana = """
            {
              "pairs": [
                {
                  "chainId": "solana",
                  "baseToken": { "address": "${solanaMint.lowercase()}" },
                  "priceUsd": "150.0",
                  "liquidity": { "usd": 500000.0 }
                }
              ]
            }
        """.trimIndent()
        assertNull(
            TorUnlistedPriceClient.parseDexScreener(wrongCaseSolana, BlockchainType.Solana, solanaMint)
        )

        // Reject zero, negative, NaN, and Infinity prices
        for (badPrice in listOf("\"0\"", "\"-1.5\"", "\"NaN\"", "\"Infinity\"", "null", "\"\"")) {
            val badJson = """
                {
                  "pairs": [
                    {
                      "chainId": "ethereum",
                      "baseToken": { "address": "$evmAddress" },
                      "priceUsd": $badPrice,
                      "liquidity": { "usd": 100000 }
                    }
                  ]
                }
            """.trimIndent()
            assertNull("Should reject priceUsd=$badPrice", TorUnlistedPriceClient.parseDexScreener(badJson, BlockchainType.Ethereum, evmAddress))
        }
    }

    // -------------------------------------------------------------------------
    // 3. TorUnlistedPriceClient: GeckoTerminal Parser
    // -------------------------------------------------------------------------

    @Test
    fun `geckoterminal parser verifies address, picks deepest pool reserve and 24h change`() {
        val json = """
            {
              "data": {
                "id": "eth_${evmAddress.lowercase()}",
                "type": "token",
                "attributes": {
                  "address": "${evmAddress.lowercase()}",
                  "price_usd": "0.00425"
                }
              },
              "included": [
                {
                  "type": "dex",
                  "attributes": { "reserve_in_usd": "999999999" }
                },
                {
                  "type": "pool",
                  "attributes": {
                    "reserve_in_usd": "7500.00",
                    "price_change_percentage": { "h24": "-1.2" }
                  }
                },
                {
                  "type": "pool",
                  "attributes": {
                    "reserve_in_usd": "62000.50",
                    "price_change_percentage": { "h24": "8.35" }
                  }
                }
              ]
            }
        """.trimIndent()

        val result = TorUnlistedPriceClient.parseGeckoTerminal(
            json = json,
            blockchainType = BlockchainType.Ethereum,
            tokenAddress = evmAddress,
            fetchedAtMillis = 1_700_000_000_000L,
        )

        assertNotNull(result)
        assertEquals(0, BigDecimal("0.00425").compareTo(result!!.usdPrice))
        assertEquals(0, BigDecimal("8.35").compareTo(result.change24h!!))
        assertEquals(0, BigDecimal("62000.50").compareTo(result.liquidityUsd!!))
        assertEquals(UnlistedTokenPriceRoute.GeckoTerminalTor, result.route)
    }

    @Test
    fun `geckoterminal parser rejects missing pools, low reserves, and mismatched addresses`() {
        val noIncluded = """
            {
              "data": {
                "attributes": { "address": "$evmAddress", "price_usd": "1.0" }
              }
            }
        """.trimIndent()
        assertNull(TorUnlistedPriceClient.parseGeckoTerminal(noIncluded, BlockchainType.Ethereum, evmAddress))

        val shallowPool = """
            {
              "data": {
                "attributes": { "address": "$evmAddress", "price_usd": "1.0" }
              },
              "included": [
                { "type": "pool", "attributes": { "reserve_in_usd": "99.9" } }
              ]
            }
        """.trimIndent()
        assertNull(TorUnlistedPriceClient.parseGeckoTerminal(shallowPool, BlockchainType.Ethereum, evmAddress))

        val smallGenuinePool = """
            {
              "data": {
                "attributes": { "address": "$evmAddress", "price_usd": "0.15" }
              },
              "included": [
                { "type": "pool", "attributes": { "reserve_in_usd": "500.0" } }
              ]
            }
        """.trimIndent()
        val smallGecko = TorUnlistedPriceClient.parseGeckoTerminal(smallGenuinePool, BlockchainType.Ethereum, evmAddress)
        assertNotNull(smallGecko)
        assertEquals(0, BigDecimal("0.15").compareTo(smallGecko!!.usdPrice))

        val spoofedAddress = """
            {
              "data": {
                "attributes": { "address": "0x000000000000000000000000000000000000beef", "price_usd": "1.0" }
              },
              "included": [
                { "type": "pool", "attributes": { "reserve_in_usd": "999999.0" } }
              ]
            }
        """.trimIndent()
        assertNull(TorUnlistedPriceClient.parseGeckoTerminal(spoofedAddress, BlockchainType.Ethereum, evmAddress))
    }

    // -------------------------------------------------------------------------
    // 4. TorUnlistedPriceClient: DefiLlama Parser
    // -------------------------------------------------------------------------

    @Test
    fun `defillama parser matches chain key case-insensitively on EVM and checks confidence`() {
        val json = """
            {
              "coins": {
                "ethereum:${evmAddress.lowercase()}": {
                  "price": 3.14159,
                  "confidence": 0.92
                }
              }
            }
        """.trimIndent()

        val result = TorUnlistedPriceClient.parseDefiLlama(
            json = json,
            blockchainType = BlockchainType.Ethereum,
            tokenAddress = evmAddress,
            fetchedAtMillis = 1_700_000_000_000L,
        )

        assertNotNull(result)
        assertEquals(0, BigDecimal("3.14159").compareTo(result!!.usdPrice))
        assertNull(result.change24h)
        assertEquals(UnlistedTokenPriceRoute.DefiLlamaTor, result.route)

        // Low confidence (< 0.5) must be rejected
        val lowConf = """
            {
              "coins": {
                "ethereum:${evmAddress.lowercase()}": {
                  "price": 3.14,
                  "confidence": 0.49
                }
              }
            }
        """.trimIndent()
        assertNull(TorUnlistedPriceClient.parseDefiLlama(lowConf, BlockchainType.Ethereum, evmAddress))

        // Wrong chain prefix must be rejected
        val wrongChain = """
            {
              "coins": {
                "bsc:${evmAddress.lowercase()}": {
                  "price": 3.14,
                  "confidence": 0.99
                }
              }
            }
        """.trimIndent()
        assertNull(TorUnlistedPriceClient.parseDefiLlama(wrongChain, BlockchainType.Ethereum, evmAddress))

        // Non-EVM exact case match required
        val wrongCaseSol = """
            {
              "coins": {
                "solana:${solanaMint.lowercase()}": {
                  "price": 12.0,
                  "confidence": 0.95
                }
              }
            }
        """.trimIndent()
        assertNull(TorUnlistedPriceClient.parseDefiLlama(wrongCaseSol, BlockchainType.Solana, solanaMint))

        // Malformed JSON returns null safely
        assertNull(TorUnlistedPriceClient.parseDefiLlama("{not valid json", BlockchainType.Ethereum, evmAddress))
    }

    // -------------------------------------------------------------------------
    // 5. UnlistedTokenPriceManager: Route Matrix & Fail-Closed Tor Guarantees
    // -------------------------------------------------------------------------

    @Test
    fun `route Off never calls on-chain or Tor and never starts auxiliary Tor`() = runBlocking {
        val settings = FakeSettingsHolder(
            initialRoute = UnlistedTokenPriceRoute.Off,
            initialTorMode = UnlistedPriceTorMode.OnDemand,
        )
        val tor = FakeTorManager(isTorEnabled = false)
        val onChainCalls = AtomicInteger(0)
        val torCalls = AtomicInteger(0)

        val manager = UnlistedTokenPriceManager(
            localStorage = settings.storage,
            torManager = tor,
            resolveToken = { testToken(it) },
            resolveNativeUsdPrice = { BigDecimal("3000") },
            resolveUsdToCurrencyRate = { BigDecimal.ONE },
            fetchOnChainDexPrice = { _, _ ->
                onChainCalls.incrementAndGet()
                UnlistedTokenPriceResult(BigDecimal("1.0"), route = UnlistedTokenPriceRoute.OnChainDex)
            },
            fetchTorProviderPrice = { _, route, _ ->
                torCalls.incrementAndGet()
                UnlistedTokenPriceResult(BigDecimal("2.0"), route = route)
            },
            torRequestJitterMs = { 0L },
            dispatcher = Dispatchers.Default,
        )

        try {
            manager.requestPrice(evmCustomUid)
            delay(100)
            assertEquals(0, onChainCalls.get())
            assertEquals(0, torCalls.get())
            assertEquals(0, tor.ensureAuxiliaryStartCalls.get())
            assertNull(manager.getCachedResult(evmCustomUid))
        } finally {
            manager.clear()
        }
    }

    @Test
    fun `route OnChainDex only calls on-chain and never starts auxiliary Tor`() = runBlocking {
        val settings = FakeSettingsHolder(
            initialRoute = UnlistedTokenPriceRoute.OnChainDex,
            initialTorMode = UnlistedPriceTorMode.OnDemand,
        )
        val tor = FakeTorManager(isTorEnabled = false)
        val onChainCalls = AtomicInteger(0)
        val torCalls = AtomicInteger(0)
        val now = AtomicLong(1_700_000_000_000L)

        val manager = UnlistedTokenPriceManager(
            localStorage = settings.storage,
            torManager = tor,
            resolveToken = { testToken(it) },
            resolveNativeUsdPrice = { BigDecimal("2500") },
            resolveUsdToCurrencyRate = { code -> if (code == "NGN") BigDecimal("1500") else BigDecimal.ONE },
            fetchOnChainDexPrice = { _, nativeUsd ->
                onChainCalls.incrementAndGet()
                assertEquals(BigDecimal("2500"), nativeUsd)
                UnlistedTokenPriceResult(
                    usdPrice = BigDecimal("2.50"),
                    route = UnlistedTokenPriceRoute.OnChainDex,
                    fetchedAtMillis = now.get(),
                )
            },
            fetchTorProviderPrice = { _, route, _ ->
                torCalls.incrementAndGet()
                UnlistedTokenPriceResult(BigDecimal("9.99"), route = route)
            },
            clock = { now.get() },
            torRequestJitterMs = { 0L },
            dispatcher = Dispatchers.Default,
        )

        try {
            val coinPrice = withTimeout(2_000) {
                manager.coinPriceFlow(evmCustomUid, "NGN").first()
            }
            assertEquals(1, onChainCalls.get())
            assertEquals(0, torCalls.get())
            assertEquals(0, tor.ensureAuxiliaryStartCalls.get())
            assertEquals(evmCustomUid, coinPrice.coinUid)
            assertEquals("NGN", coinPrice.currencyCode)
            assertEquals(0, BigDecimal("3750.00").compareTo(coinPrice.value))
            assertEquals(1_700_000_000L, coinPrice.timestamp)
        } finally {
            manager.clear()
        }
    }

    @Test
    fun `RequireFullTor fails closed when full Tor is disabled and never starts auxiliary Tor`() = runBlocking {
        val settings = FakeSettingsHolder(
            initialRoute = UnlistedTokenPriceRoute.DexScreenerTor,
            initialTorMode = UnlistedPriceTorMode.RequireFullTor,
        )
        val tor = FakeTorManager(
            isTorEnabled = false,
            initialTorStatus = TorStatus.Closed,
            initialPriceTorStatus = TorStatus.Closed,
            proxy = validProxy, // Even if a proxy were present, isTorEnabled == false must fail closed
        )
        val torCalls = AtomicInteger(0)

        val manager = UnlistedTokenPriceManager(
            localStorage = settings.storage,
            torManager = tor,
            resolveToken = { testToken(it) },
            resolveNativeUsdPrice = { null },
            resolveUsdToCurrencyRate = { BigDecimal.ONE },
            fetchOnChainDexPrice = { _, _ -> null },
            fetchTorProviderPrice = { _, route, _ ->
                torCalls.incrementAndGet()
                UnlistedTokenPriceResult(BigDecimal("5.0"), route = route)
            },
            torRequestJitterMs = { 0L },
            dispatcher = Dispatchers.Default,
        )

        try {
            manager.requestPrice(evmCustomUid)
            delay(150)
            assertEquals(0, tor.ensureAuxiliaryStartCalls.get())
            assertEquals(0, torCalls.get())
            assertTrue(manager.pricesFlow.value.isEmpty())

            // Enabling full Tor and connecting allows the retry to succeed
            tor.isTorEnabled = true
            tor.priceTorStatusFlow.value = TorStatus.Connected
            tor.torStatusFlow.value = TorStatus.Connected

            val prices = withTimeout(2_000) {
                manager.pricesFlow.first { it.containsKey(evmCustomUid) }
            }
            assertEquals(0, tor.ensureAuxiliaryStartCalls.get())
            assertEquals(1, torCalls.get())
            assertEquals(0, BigDecimal("5.0").compareTo(prices[evmCustomUid]!!.usdPrice))
        } finally {
            manager.clear()
        }
    }

    @Test
    fun `OnDemand starts auxiliary Tor when full Tor is off and fetches once connected`() = runBlocking {
        val settings = FakeSettingsHolder(
            initialRoute = UnlistedTokenPriceRoute.GeckoTerminalTor,
            initialTorMode = UnlistedPriceTorMode.OnDemand,
        )
        val tor = FakeTorManager(
            isTorEnabled = false,
            initialTorStatus = TorStatus.Closed,
            initialPriceTorStatus = TorStatus.Closed,
            proxy = null,
        )
        tor.onEnsureAuxiliaryStarted = {
            launch {
                tor.priceTorStatusFlow.value = TorStatus.Connecting
                delay(40)
                tor.proxy = validProxy
                tor.priceTorStatusFlow.value = TorStatus.Connected
            }
        }

        val usedRoutes = CopyOnWriteArrayList<UnlistedTokenPriceRoute>()
        val manager = UnlistedTokenPriceManager(
            localStorage = settings.storage,
            torManager = tor,
            resolveToken = { null }, // Also verifies Tor routes work directly from TokenQuery without resolved Token
            resolveNativeUsdPrice = { null },
            resolveUsdToCurrencyRate = { BigDecimal.ONE },
            fetchOnChainDexPrice = { _, _ -> null },
            fetchTorProviderPrice = { proxy, route, query ->
                assertEquals(validProxy, proxy)
                assertEquals(solanaQuery, query)
                usedRoutes.add(route)
                UnlistedTokenPriceResult(BigDecimal("0.42"), route = route)
            },
            torRequestJitterMs = { 0L },
            dispatcher = Dispatchers.Default,
        )

        try {
            manager.requestPrice(solanaCustomUid)
            val prices = withTimeout(2_000) {
                manager.pricesFlow.first { it.containsKey(solanaCustomUid) }
            }
            assertTrue(tor.ensureAuxiliaryStartCalls.get() >= 1)
            assertEquals(listOf(UnlistedTokenPriceRoute.GeckoTerminalTor), usedRoutes)
            assertEquals(0, BigDecimal("0.42").compareTo(prices[solanaCustomUid]!!.usdPrice))
        } finally {
            manager.clear()
        }
    }

    @Test
    fun `Auto prefers OnChainDex when available and makes zero Tor calls`() = runBlocking {
        val settings = FakeSettingsHolder(
            initialRoute = UnlistedTokenPriceRoute.Auto,
            initialTorMode = UnlistedPriceTorMode.OnDemand,
        )
        val tor = FakeTorManager(isTorEnabled = false)
        val onChainCalls = AtomicInteger(0)
        val torCalls = AtomicInteger(0)

        val manager = UnlistedTokenPriceManager(
            localStorage = settings.storage,
            torManager = tor,
            resolveToken = { testToken(it) },
            resolveNativeUsdPrice = { BigDecimal("3000") },
            resolveUsdToCurrencyRate = { BigDecimal.ONE },
            fetchOnChainDexPrice = { _, _ ->
                onChainCalls.incrementAndGet()
                UnlistedTokenPriceResult(BigDecimal("7.77"), route = UnlistedTokenPriceRoute.OnChainDex)
            },
            fetchTorProviderPrice = { _, route, _ ->
                torCalls.incrementAndGet()
                UnlistedTokenPriceResult(BigDecimal("8.88"), route = route)
            },
            torRequestJitterMs = { 0L },
            dispatcher = Dispatchers.Default,
        )

        try {
            manager.requestPrice(evmCustomUid)
            val prices = withTimeout(2_000) {
                manager.pricesFlow.first { it.containsKey(evmCustomUid) }
            }
            assertEquals(1, onChainCalls.get())
            assertEquals(0, torCalls.get())
            assertEquals(0, tor.ensureAuxiliaryStartCalls.get())
            assertEquals(UnlistedTokenPriceRoute.OnChainDex, prices[evmCustomUid]!!.route)
            assertEquals(0, BigDecimal("7.77").compareTo(prices[evmCustomUid]!!.usdPrice))
        } finally {
            manager.clear()
        }
    }

    @Test
    fun `Auto falls back DexScreener to GeckoTerminal to DefiLlama when earlier providers return null`() = runBlocking {
        val settings = FakeSettingsHolder(
            initialRoute = UnlistedTokenPriceRoute.Auto,
            initialTorMode = UnlistedPriceTorMode.OnDemand,
        )
        val tor = FakeTorManager(
            isTorEnabled = false,
            initialPriceTorStatus = TorStatus.Connected,
            proxy = validProxy,
        )
        val attemptedTorRoutes = CopyOnWriteArrayList<UnlistedTokenPriceRoute>()

        val manager = UnlistedTokenPriceManager(
            localStorage = settings.storage,
            torManager = tor,
            resolveToken = { testToken(it) },
            resolveNativeUsdPrice = { BigDecimal("3000") },
            resolveUsdToCurrencyRate = { BigDecimal.ONE },
            fetchOnChainDexPrice = { _, _ -> null },
            fetchTorProviderPrice = { _, route, _ ->
                attemptedTorRoutes.add(route)
                if (route == UnlistedTokenPriceRoute.DefiLlamaTor) {
                    UnlistedTokenPriceResult(BigDecimal("0.19"), route = route)
                } else {
                    null
                }
            },
            torRequestJitterMs = { 0L },
            dispatcher = Dispatchers.Default,
        )

        try {
            manager.requestPrice(evmCustomUid)
            val prices = withTimeout(2_000) {
                manager.pricesFlow.first { it.containsKey(evmCustomUid) }
            }
            assertEquals(
                listOf(
                    UnlistedTokenPriceRoute.DexScreenerTor,
                    UnlistedTokenPriceRoute.GeckoTerminalTor,
                    UnlistedTokenPriceRoute.DefiLlamaTor,
                ),
                attemptedTorRoutes,
            )
            assertEquals(UnlistedTokenPriceRoute.DefiLlamaTor, prices[evmCustomUid]!!.route)
            assertEquals(0, BigDecimal("0.19").compareTo(prices[evmCustomUid]!!.usdPrice))
        } finally {
            manager.clear()
        }
    }

    @Test
    fun `switching route to Off or Tor mode to RequireFullTor clears cache and stops auxiliary Tor`() = runBlocking {
        val settings = FakeSettingsHolder(
            initialRoute = UnlistedTokenPriceRoute.DexScreenerTor,
            initialTorMode = UnlistedPriceTorMode.OnDemand,
        )
        val tor = FakeTorManager(
            isTorEnabled = false,
            initialPriceTorStatus = TorStatus.Connected,
            proxy = validProxy,
        )

        val manager = UnlistedTokenPriceManager(
            localStorage = settings.storage,
            torManager = tor,
            resolveToken = { testToken(it) },
            resolveNativeUsdPrice = { null },
            resolveUsdToCurrencyRate = { BigDecimal.ONE },
            fetchOnChainDexPrice = { _, _ -> null },
            fetchTorProviderPrice = { _, route, _ ->
                UnlistedTokenPriceResult(BigDecimal("3.33"), route = route)
            },
            torRequestJitterMs = { 0L },
            dispatcher = Dispatchers.Default,
        )

        try {
            manager.requestPrice(evmCustomUid)
            withTimeout(2_000) {
                manager.pricesFlow.first { it.containsKey(evmCustomUid) }
            }

            // Switch route to Off -> clears cache & stops auxiliary Tor
            settings.route = UnlistedTokenPriceRoute.Off
            withTimeout(2_000) {
                manager.pricesFlow.first { it.isEmpty() }
            }
            assertTrue(tor.stopAuxiliaryCalls.get() >= 1)
            assertNull(manager.getCachedResult(evmCustomUid))

            // Switch back to DexScreenerTor, populate cache, then switch TorMode to RequireFullTor
            settings.route = UnlistedTokenPriceRoute.DexScreenerTor
            withTimeout(2_000) {
                manager.pricesFlow.first { it.containsKey(evmCustomUid) }
            }
            val stopCountBeforeModeSwitch = tor.stopAuxiliaryCalls.get()
            settings.torMode = UnlistedPriceTorMode.RequireFullTor
            withTimeout(2_000) {
                manager.pricesFlow.first { it.isEmpty() }
            }
            assertTrue(tor.stopAuxiliaryCalls.get() > stopCountBeforeModeSwitch)
        } finally {
            manager.clear()
        }
    }

    @Test
    fun `non-custom catalogue coin UIDs are completely ignored`() = runBlocking {
        val settings = FakeSettingsHolder(
            initialRoute = UnlistedTokenPriceRoute.Auto,
            initialTorMode = UnlistedPriceTorMode.OnDemand,
        )
        val tor = FakeTorManager(
            isTorEnabled = false,
            initialPriceTorStatus = TorStatus.Connected,
            proxy = validProxy,
        )
        val onChainCalls = AtomicInteger(0)
        val torCalls = AtomicInteger(0)

        val manager = UnlistedTokenPriceManager(
            localStorage = settings.storage,
            torManager = tor,
            resolveToken = { testToken(it) },
            resolveNativeUsdPrice = { BigDecimal("3000") },
            resolveUsdToCurrencyRate = { BigDecimal.ONE },
            fetchOnChainDexPrice = { _, _ ->
                onChainCalls.incrementAndGet()
                UnlistedTokenPriceResult(BigDecimal("1.0"), route = UnlistedTokenPriceRoute.OnChainDex)
            },
            fetchTorProviderPrice = { _, route, _ ->
                torCalls.incrementAndGet()
                UnlistedTokenPriceResult(BigDecimal("1.0"), route = route)
            },
            torRequestJitterMs = { 0L },
            dispatcher = Dispatchers.Default,
        )

        try {
            manager.requestPrice("ethereum")
            manager.requestPrice("bitcoin")
            assertNull(manager.getCachedResult("ethereum"))
            assertNull(manager.getCachedCoinPrice("bitcoin", "USD"))
            delay(100)
            assertEquals(0, onChainCalls.get())
            assertEquals(0, torCalls.get())
            assertTrue(manager.pricesFlow.value.isEmpty())
        } finally {
            manager.clear()
        }
    }

    // -------------------------------------------------------------------------
    // 6. TorManager.parseListenerPort
    // -------------------------------------------------------------------------

    @Test
    fun `TorManager parseListenerPort extracts valid ports and rejects invalid or blocked values`() {
        assertEquals(43215, TorManager.parseListenerPort("\"127.0.0.1:43215\""))
        assertEquals(9050, TorManager.parseListenerPort("127.0.0.1:9050"))
        assertEquals(8118, TorManager.parseListenerPort("\"127.0.0.1:8118\" \"[::1]:8118\""))
        assertEquals(2, TorManager.parseListenerPort("\"127.0.0.1:2\""))
        assertEquals(65535, TorManager.parseListenerPort("\"127.0.0.1:65535\""))

        for (invalid in listOf("", "127.0.0.1", "127.0.0.1:0", "127.0.0.1:1", "127.0.0.1:65536", "127.0.0.1:99999", "127.0.0.1:abc")) {
            assertNull("Expected null for '$invalid'", TorManager.parseListenerPort(invalid))
        }
    }

    // -------------------------------------------------------------------------
    // 7. Reactive NGN FX conversion for unlisted tokens
    // -------------------------------------------------------------------------

    @Test
    fun `unlisted token NGN flows emit converted price as soon as NGN FX rate arrives`() = runBlocking {
        val settings = FakeSettingsHolder(
            initialRoute = UnlistedTokenPriceRoute.OnChainDex,
            initialTorMode = UnlistedPriceTorMode.OnDemand,
        )
        val tor = FakeTorManager(isTorEnabled = false)
        val ngnRateFlow = MutableStateFlow<BigDecimal?>(null)
        val eurRateFlow = MutableStateFlow<BigDecimal?>(null)
        val bscQuery = TokenQuery(
            BlockchainType.BinanceSmartChain,
            TokenType.Eip20("0x6ec90334d89dbdc89e08a133271be3d104128edb"),
        )
        val customUid = bscQuery.customCoinUid

        val manager = UnlistedTokenPriceManager(
            localStorage = settings.storage,
            torManager = tor,
            resolveToken = { testToken(it) },
            resolveNativeUsdPrice = { BigDecimal("600") },
            resolveUsdToCurrencyRate = { code ->
                when {
                    code.equals("NGN", ignoreCase = true) -> ngnRateFlow.value
                    code.equals("EUR", ignoreCase = true) -> eurRateFlow.value
                    else -> BigDecimal.ONE
                }
            },
            fetchOnChainDexPrice = { _, _ ->
                UnlistedTokenPriceResult(
                    usdPrice = BigDecimal("0.00001"),
                    route = UnlistedTokenPriceRoute.OnChainDex,
                )
            },
            observeUsdToCurrencyRate = { code ->
                when {
                    code.equals("NGN", ignoreCase = true) -> ngnRateFlow
                    code.equals("EUR", ignoreCase = true) -> eurRateFlow
                    else -> MutableStateFlow(BigDecimal.ONE)
                }
            },
            torRequestJitterMs = { 0L },
            dispatcher = Dispatchers.Default,
        )

        try {
            // Wait for USD price to load while NGN and EUR FX rates are still null
            withTimeout(3_000) {
                manager.requestPrice(customUid)
                manager.pricesFlow.first { it.containsKey(customUid) }
            }
            assertNull(manager.getCachedCoinPrice(customUid, "NGN"))
            assertNull(manager.getCachedCoinPrice(customUid, "EUR"))

            val collectedNgn = mutableListOf<Map<String, io.horizontalsystems.marketkit.models.CoinPrice>>()
            val collector = launch(Dispatchers.Default) {
                manager.coinPriceMapFlow(listOf(customUid), "NGN").collect { map ->
                    collectedNgn.add(map)
                }
            }

            // Deliver NGN and EUR FX rates asynchronously
            delay(50)
            ngnRateFlow.value = BigDecimal("1400")
            eurRateFlow.value = BigDecimal("0.92")

            val convertedNgn = withTimeout(3_000) {
                manager.coinPriceMapFlow(listOf(customUid), "NGN").first { it.containsKey(customUid) }
            }
            val ngnPrice = convertedNgn[customUid]
            assertNotNull(ngnPrice)
            assertEquals("NGN", ngnPrice!!.currencyCode)
            assertEquals(0, BigDecimal("0.014").compareTo(ngnPrice.value))

            val convertedEur = withTimeout(3_000) {
                manager.coinPriceFlow(customUid, "EUR").first()
            }
            assertEquals("EUR", convertedEur.currencyCode)
            assertEquals(0, BigDecimal("0.0000092").compareTo(convertedEur.value))

            // Verify existing collector also received the reactive NGN emission without re-fetching
            withTimeout(3_000) {
                while (collectedNgn.none { it.containsKey(customUid) }) {
                    delay(10)
                }
            }
            collector.cancel()
        } finally {
            manager.clear()
        }
    }
}
