package io.horizontalsystems.walletkit.core.managers.unlistedprice

import io.horizontalsystems.marketkit.models.BlockchainType
import io.horizontalsystems.marketkit.models.CoinPrice
import io.horizontalsystems.marketkit.models.Token
import io.horizontalsystems.marketkit.models.TokenQuery
import io.horizontalsystems.walletkit.core.Clearable
import io.horizontalsystems.walletkit.core.ILocalStorage
import io.horizontalsystems.walletkit.core.ITorManager
import io.horizontalsystems.walletkit.core.customCoinPrefix
import io.horizontalsystems.walletkit.core.managers.MarketKitWrapper
import io.horizontalsystems.walletkit.core.managers.NgnRateManager
import io.horizontalsystems.walletkit.modules.settings.privacy.tor.TorStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.math.BigDecimal
import java.net.Proxy
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

/**
 * Coordinates price discovery for unlisted (custom-added) tokens across on-chain DEX pricing and
 * Tor-isolated public price APIs, enforcing strict fail-closed privacy guarantees.
 */
class UnlistedTokenPriceManager(
    private val localStorage: ILocalStorage,
    private val torManager: ITorManager,
    private val resolveToken: (TokenQuery) -> Token?,
    private val resolveNativeUsdPrice: (BlockchainType) -> BigDecimal?,
    private val resolveUsdToCurrencyRate: (String) -> BigDecimal?,
    private val fetchOnChainDexPrice: suspend (Token, BigDecimal?) -> UnlistedTokenPriceResult?,
    private val observeUsdToCurrencyRate: (String) -> Flow<BigDecimal?> = { code ->
        flowOf(resolveUsdToCurrencyRate(code))
    },
    private val fetchTorProviderPrice: suspend (Proxy, UnlistedTokenPriceRoute, TokenQuery) -> UnlistedTokenPriceResult? =
        defaultTorProviderFetcher(),
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val torRequestJitterMs: () -> Long = { Random.nextLong(MIN_TOR_JITTER_MS, MAX_TOR_JITTER_MS + 1) },
    private val torConnectTimeoutMs: Long = TOR_CONNECT_TIMEOUT_MS,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
) : Clearable {

    private data class CacheEntry(
        val result: UnlistedTokenPriceResult,
        val configuredRoute: UnlistedTokenPriceRoute,
        val configuredTorMode: UnlistedPriceTorMode,
        val cachedAtMillis: Long,
    )

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val cacheLock = Any()
    private val cache = mutableMapOf<String, CacheEntry>()
    private val trackedCoinUids = mutableSetOf<String>()
    private val inFlightJobs = mutableMapOf<String, Job>()
    private val generation = AtomicLong(0L)

    // Serialize Tor-backed lookups so multiple custom tokens in Balances are queried one-by-one
    // with random jitter rather than as a correlatable burst.
    private val torSemaphore = Semaphore(1)

    @Volatile
    private var lastTorRequestAtMillis: Long = 0L

    @Volatile
    private var activeRoute: UnlistedTokenPriceRoute = localStorage.unlistedTokenPriceRoute

    @Volatile
    private var activeTorMode: UnlistedPriceTorMode = localStorage.unlistedPriceTorMode

    private val _pricesFlow = MutableStateFlow<Map<String, UnlistedTokenPriceResult>>(emptyMap())
    val pricesFlow: StateFlow<Map<String, UnlistedTokenPriceResult>> = _pricesFlow.asStateFlow()

    init {
        observeSettingsChanges()
        observeTorConnections()
    }

    fun requestPrice(coinUid: String) {
        requestPriceInternal(coinUid, force = false)
    }

    fun getCachedResult(coinUid: String): UnlistedTokenPriceResult? {
        if (!isCustomCoinUid(coinUid)) return null
        val route = localStorage.unlistedTokenPriceRoute
        val torMode = localStorage.unlistedPriceTorMode
        if (route == UnlistedTokenPriceRoute.Off) return null

        val now = clock()
        var shouldFetch = false
        val validResult = synchronized(cacheLock) {
            trackedCoinUids.add(coinUid)
            val entry = cache[coinUid]
            if (entry == null || entry.configuredRoute != route || entry.configuredTorMode != torMode) {
                shouldFetch = true
                null
            } else {
                val age = now - entry.cachedAtMillis
                if (age >= FRESH_TTL_MS) {
                    shouldFetch = true
                }
                if (age < EXPIRATION_MS) entry.result else null
            }
        }

        if (shouldFetch) {
            requestPriceInternal(coinUid, force = false)
        }
        return validResult
    }

    fun getCachedCoinPrice(coinUid: String, currencyCode: String): CoinPrice? {
        val result = getCachedResult(coinUid) ?: return null
        return toCoinPrice(coinUid, currencyCode, result)
    }

    fun coinPriceFlow(coinUid: String, currencyCode: String): Flow<CoinPrice> {
        if (!isCustomCoinUid(coinUid)) return emptyFlow()
        val rateFlow = observeUsdToCurrencyRate(currencyCode).distinctUntilChanged()
        return combine(
            pricesFlow.onStart { requestPrice(coinUid) },
            rateFlow,
        ) { map, rate ->
            val result = map[coinUid] ?: return@combine null
            toCoinPrice(coinUid, currencyCode, result, rate)
        }
            .filterNotNull()
            .distinctUntilChanged()
    }

    fun coinPriceMapFlow(coinUids: List<String>, currencyCode: String): Flow<Map<String, CoinPrice>> {
        val customUids = coinUids.filter { isCustomCoinUid(it) }.distinct()
        if (customUids.isEmpty()) return emptyFlow()
        val rateFlow = observeUsdToCurrencyRate(currencyCode).distinctUntilChanged()
        return combine(
            pricesFlow.onStart { customUids.forEach { requestPrice(it) } },
            rateFlow,
        ) { map, rate ->
            buildMap {
                for (uid in customUids) {
                    val result = map[uid] ?: continue
                    val coinPrice = toCoinPrice(uid, currencyCode, result, rate) ?: continue
                    put(uid, coinPrice)
                }
            }
        }.distinctUntilChanged()
    }

    fun refresh(coinUids: Collection<String> = emptyList()) {
        val targets = if (coinUids.isEmpty()) {
            synchronized(cacheLock) { trackedCoinUids.toList() }
        } else {
            coinUids.filter { isCustomCoinUid(it) }.distinct()
        }
        targets.forEach { requestPriceInternal(it, force = true) }
    }

    override fun clear() {
        generation.incrementAndGet()
        val jobsToCancel = synchronized(cacheLock) {
            val jobs = inFlightJobs.values.toList()
            inFlightJobs.clear()
            cache.clear()
            trackedCoinUids.clear()
            jobs
        }
        jobsToCancel.forEach { it.cancel() }
        _pricesFlow.value = emptyMap()
        scope.cancel()
    }

    private fun requestPriceInternal(coinUid: String, force: Boolean) {
        if (!isCustomCoinUid(coinUid)) return
        val tokenQuery = parseCustomTokenQuery(coinUid) ?: return

        val route = localStorage.unlistedTokenPriceRoute
        val torMode = localStorage.unlistedPriceTorMode

        val expectedGeneration: Long
        synchronized(cacheLock) {
            trackedCoinUids.add(coinUid)
            if (route == UnlistedTokenPriceRoute.Off) return

            if (inFlightJobs[coinUid]?.isActive == true) return

            if (!force) {
                val entry = cache[coinUid]
                if (entry != null &&
                    entry.configuredRoute == route &&
                    entry.configuredTorMode == torMode &&
                    (clock() - entry.cachedAtMillis) < FRESH_TTL_MS
                ) {
                    return
                }
            }

            expectedGeneration = generation.get()
            lateinit var launchedJob: Job
            launchedJob = scope.launch {
                try {
                    val result = fetchForRoute(tokenQuery, route, torMode, expectedGeneration)
                    if (result != null && result.usdPrice > BigDecimal.ZERO) {
                        storeResult(coinUid, result, route, torMode, expectedGeneration)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    // Fail silently; keep any valid cached price until expiration.
                } finally {
                    synchronized(cacheLock) {
                        if (inFlightJobs[coinUid] === launchedJob) {
                            inFlightJobs.remove(coinUid)
                        }
                    }
                }
            }
            inFlightJobs[coinUid] = launchedJob
        }
    }

    private suspend fun fetchForRoute(
        tokenQuery: TokenQuery,
        route: UnlistedTokenPriceRoute,
        torMode: UnlistedPriceTorMode,
        expectedGeneration: Long,
    ): UnlistedTokenPriceResult? {
        if (generation.get() != expectedGeneration) return null
        val token = resolveToken(tokenQuery)

        return when (route) {
            UnlistedTokenPriceRoute.Off -> null

            UnlistedTokenPriceRoute.OnChainDex -> {
                if (token == null) return null
                fetchOnChainSafely(token)
            }

            UnlistedTokenPriceRoute.DexScreenerTor,
            UnlistedTokenPriceRoute.GeckoTerminalTor,
            UnlistedTokenPriceRoute.DefiLlamaTor -> {
                if (!ensureTorReady(torMode)) return null
                executeSerializedTorLookup(torMode, route, tokenQuery, expectedGeneration)
            }

            UnlistedTokenPriceRoute.Auto -> {
                if (token != null) {
                    val onChain = fetchOnChainSafely(token)
                    if (onChain != null && onChain.usdPrice > BigDecimal.ZERO) {
                        return onChain
                    }
                }

                if (generation.get() != expectedGeneration) return null
                if (!ensureTorReady(torMode)) return null

                for (providerRoute in AUTO_TOR_FALLBACK_ORDER) {
                    currentCoroutineContext().ensureActive()
                    if (generation.get() != expectedGeneration) return null
                    val torResult = executeSerializedTorLookup(
                        torMode = torMode,
                        route = providerRoute,
                        tokenQuery = tokenQuery,
                        expectedGeneration = expectedGeneration,
                    )
                    if (torResult != null && torResult.usdPrice > BigDecimal.ZERO) {
                        return torResult
                    }
                }
                null
            }
        }
    }

    private suspend fun fetchOnChainSafely(token: Token): UnlistedTokenPriceResult? {
        val nativeUsdPrice = try {
            resolveNativeUsdPrice(token.blockchainType)
        } catch (_: Throwable) {
            null
        }
        return try {
            fetchOnChainDexPrice(token, nativeUsdPrice)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }

    private suspend fun ensureTorReady(torMode: UnlistedPriceTorMode): Boolean {
        return when (torMode) {
            UnlistedPriceTorMode.RequireFullTor -> {
                torManager.isTorEnabled &&
                    torManager.torStatusFlow.value == TorStatus.Connected &&
                    TorUnlistedPriceClient.isValidTorProxy(torManager.priceHttpProxy())
            }

            UnlistedPriceTorMode.OnDemand -> {
                if (torManager.priceTorStatusFlow.value == TorStatus.Connected &&
                    TorUnlistedPriceClient.isValidTorProxy(torManager.priceHttpProxy())
                ) {
                    return true
                }

                if (!torManager.isTorEnabled) {
                    torManager.ensureAuxiliaryTorStarted()
                }

                var sawConnecting = torManager.priceTorStatusFlow.value == TorStatus.Connecting
                val terminalStatus = withTimeoutOrNull(torConnectTimeoutMs) {
                    torManager.priceTorStatusFlow.first { status ->
                        when (status) {
                            TorStatus.Connected -> true
                            TorStatus.Connecting -> {
                                sawConnecting = true
                                false
                            }
                            TorStatus.Failed -> true
                            TorStatus.Closed -> sawConnecting
                        }
                    }
                }

                terminalStatus == TorStatus.Connected &&
                    TorUnlistedPriceClient.isValidTorProxy(torManager.priceHttpProxy())
            }
        }
    }

    private fun acquireReadyProxyNow(torMode: UnlistedPriceTorMode): Proxy? {
        val statusReady = when (torMode) {
            UnlistedPriceTorMode.RequireFullTor ->
                torManager.isTorEnabled && torManager.torStatusFlow.value == TorStatus.Connected
            UnlistedPriceTorMode.OnDemand ->
                torManager.priceTorStatusFlow.value == TorStatus.Connected
        }
        if (!statusReady) return null
        return torManager.priceHttpProxy()?.takeIf { TorUnlistedPriceClient.isValidTorProxy(it) }
    }

    private suspend fun executeSerializedTorLookup(
        torMode: UnlistedPriceTorMode,
        route: UnlistedTokenPriceRoute,
        tokenQuery: TokenQuery,
        expectedGeneration: Long,
    ): UnlistedTokenPriceResult? {
        return torSemaphore.withPermit {
            currentCoroutineContext().ensureActive()
            if (generation.get() != expectedGeneration) return@withPermit null

            if (lastTorRequestAtMillis > 0L) {
                val jitter = torRequestJitterMs().coerceAtLeast(0L)
                if (jitter > 0L) {
                    delay(jitter)
                }
            }

            currentCoroutineContext().ensureActive()
            if (generation.get() != expectedGeneration) return@withPermit null

            val proxy = acquireReadyProxyNow(torMode) ?: return@withPermit null
            lastTorRequestAtMillis = clock()

            try {
                fetchTorProviderPrice(proxy, route, tokenQuery)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            }
        }
    }

    private fun storeResult(
        coinUid: String,
        result: UnlistedTokenPriceResult,
        route: UnlistedTokenPriceRoute,
        torMode: UnlistedPriceTorMode,
        expectedGeneration: Long,
    ) {
        val snapshot = synchronized(cacheLock) {
            if (generation.get() != expectedGeneration) return
            if (localStorage.unlistedTokenPriceRoute != route ||
                localStorage.unlistedPriceTorMode != torMode
            ) {
                return
            }
            cache[coinUid] = CacheEntry(
                result = result,
                configuredRoute = route,
                configuredTorMode = torMode,
                cachedAtMillis = clock(),
            )
            buildActiveSnapshotLocked()
        }
        _pricesFlow.value = snapshot
    }

    private fun buildActiveSnapshotLocked(): Map<String, UnlistedTokenPriceResult> {
        val now = clock()
        val route = localStorage.unlistedTokenPriceRoute
        val torMode = localStorage.unlistedPriceTorMode
        if (route == UnlistedTokenPriceRoute.Off) return emptyMap()
        return buildMap {
            for ((uid, entry) in cache) {
                if (entry.configuredRoute == route &&
                    entry.configuredTorMode == torMode &&
                    (now - entry.cachedAtMillis) < EXPIRATION_MS
                ) {
                    put(uid, entry.result)
                }
            }
        }
    }

    private fun observeSettingsChanges() {
        scope.launch {
            combine(
                localStorage.unlistedTokenPriceRouteFlow,
                localStorage.unlistedPriceTorModeFlow,
            ) { route, torMode -> route to torMode }
                .distinctUntilChanged()
                .collect { (route, torMode) ->
                    if (route == activeRoute && torMode == activeTorMode) return@collect
                    activeRoute = route
                    activeTorMode = torMode
                    onSettingsChanged(route, torMode)
                }
        }
    }

    private fun onSettingsChanged(
        route: UnlistedTokenPriceRoute,
        torMode: UnlistedPriceTorMode,
    ) {
        generation.incrementAndGet()
        val (jobsToCancel, trackedSnapshot) = synchronized(cacheLock) {
            val jobs = inFlightJobs.values.toList()
            inFlightJobs.clear()
            cache.clear()
            jobs to trackedCoinUids.toList()
        }
        jobsToCancel.forEach { it.cancel() }

        if (!route.usesTorFallback || torMode == UnlistedPriceTorMode.RequireFullTor) {
            torManager.stopAuxiliaryTor()
        }

        _pricesFlow.value = emptyMap()

        if (route != UnlistedTokenPriceRoute.Off) {
            trackedSnapshot.forEach { requestPriceInternal(it, force = true) }
        }
    }

    private fun observeTorConnections() {
        scope.launch {
            torManager.priceTorStatusFlow
                .collect { status ->
                    if (status == TorStatus.Connected) {
                        retryMissingTrackedPrices()
                    }
                }
        }
        scope.launch {
            torManager.torStatusFlow
                .collect { status ->
                    if (status == TorStatus.Connected) {
                        retryMissingTrackedPrices()
                    }
                }
        }
    }

    private fun retryMissingTrackedPrices() {
        val route = localStorage.unlistedTokenPriceRoute
        if (!route.usesTorFallback) return

        val torMode = localStorage.unlistedPriceTorMode
        if (torMode == UnlistedPriceTorMode.RequireFullTor &&
            (!torManager.isTorEnabled || torManager.torStatusFlow.value != TorStatus.Connected)
        ) {
            return
        }

        val now = clock()
        val missing = synchronized(cacheLock) {
            trackedCoinUids.filter { uid ->
                val entry = cache[uid]
                entry == null ||
                    entry.configuredRoute != route ||
                    entry.configuredTorMode != torMode ||
                    (now - entry.cachedAtMillis) >= FRESH_TTL_MS
            }
        }
        missing.forEach { requestPriceInternal(it, force = false) }
    }

    private fun toCoinPrice(
        coinUid: String,
        currencyCode: String,
        result: UnlistedTokenPriceResult,
        explicitRate: BigDecimal? = null,
    ): CoinPrice? {
        val rate = explicitRate ?: try {
            resolveUsdToCurrencyRate(currencyCode)
        } catch (_: Throwable) {
            null
        } ?: return null

        if (rate <= BigDecimal.ZERO || result.usdPrice <= BigDecimal.ZERO) return null

        return CoinPrice(
            coinUid = coinUid,
            currencyCode = currencyCode,
            value = result.usdPrice.multiply(rate),
            diff24h = result.change24h,
            diff1d = result.change24h,
            timestamp = result.fetchedAtMillis / 1000L,
        )
    }

    private fun isCustomCoinUid(coinUid: String): Boolean =
        coinUid.startsWith(TokenQuery.customCoinPrefix)

    private fun parseCustomTokenQuery(coinUid: String): TokenQuery? =
        TokenQuery.fromId(coinUid.removePrefix(TokenQuery.customCoinPrefix))

    companion object {
        const val FRESH_TTL_MS = 120_000L
        const val EXPIRATION_MS = 600_000L
        private const val TOR_CONNECT_TIMEOUT_MS = 45_000L
        private const val MIN_TOR_JITTER_MS = 100L
        private const val MAX_TOR_JITTER_MS = 400L

        private val AUTO_TOR_FALLBACK_ORDER = listOf(
            UnlistedTokenPriceRoute.DexScreenerTor,
            UnlistedTokenPriceRoute.GeckoTerminalTor,
            UnlistedTokenPriceRoute.DefiLlamaTor,
        )

        fun defaultTorProviderFetcher(
            client: TorUnlistedPriceClient = TorUnlistedPriceClient(),
        ): suspend (Proxy, UnlistedTokenPriceRoute, TokenQuery) -> UnlistedTokenPriceResult? =
            { proxy, route, tokenQuery -> client.fetchPrice(proxy, route, tokenQuery) }

        fun defaultUsdToCurrencyRateResolver(
            marketKit: MarketKitWrapper,
        ): (String) -> BigDecimal? = { currencyCode ->
            when {
                currencyCode.equals("USD", ignoreCase = true) -> BigDecimal.ONE
                NgnRateManager.handles(currencyCode) -> {
                    NgnRateManager.ensureFresh()
                    NgnRateManager.currentRate
                }
                else -> {
                    NgnRateManager.ensureFresh()
                    NgnRateManager.rateFor(currencyCode)
                        ?: marketKit.coinPrice("tether", currencyCode)?.value
                        ?: marketKit.coinPrice("usd-coin", currencyCode)?.value
                }
            }
        }

        fun defaultUsdToCurrencyRateFlow(
            marketKit: MarketKitWrapper,
        ): (String) -> Flow<BigDecimal?> {
            val snapshotResolver = defaultUsdToCurrencyRateResolver(marketKit)
            return { currencyCode ->
                when {
                    currencyCode.equals("USD", ignoreCase = true) -> flowOf(BigDecimal.ONE)
                    NgnRateManager.handles(currencyCode) -> {
                        NgnRateManager.rateFlow.onStart { NgnRateManager.ensureFresh() }
                    }
                    else -> {
                        NgnRateManager.rateFlowFor(currencyCode)
                            .map { fxRate -> fxRate ?: snapshotResolver(currencyCode) }
                            .distinctUntilChanged()
                    }
                }
            }
        }
    }
}
