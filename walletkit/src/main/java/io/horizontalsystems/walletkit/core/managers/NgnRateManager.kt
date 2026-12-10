package io.horizontalsystems.walletkit.core.managers

import android.content.Context
import android.content.SharedPreferences
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.math.BigDecimal
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Open Swap fork: USD -> fiat FX rate manager.
 *
 * 1. Supplies USD -> NGN conversion for catalogue coins because the Horizontal Systems
 *    backend whitelists currencies server-side and does not serve NGN.
 * 2. Supplies USD -> any fiat currency (NGN, EUR, GBP, CAD, AUD, JPY, etc.) for unlisted
 *    custom tokens priced in USD on-chain or over Tor, without depending on whether USDT
 *    or USDC happens to be enabled in the user's wallet.
 *
 * Every endpoint below is asked one identical question (`latest USD rates`) by every user
 * and reveals nothing about wallet holdings.
 */
object NgnRateManager {

    const val CURRENCY = "NGN"
    private const val BASE = "USD"
    private const val PREFS_NAME = "openswap_ngn_rate_cache"
    private const val KEY_RATE = "usd_ngn_rate"
    private const val KEY_RATES_JSON = "usd_fiat_rates_json"
    private const val KEY_FETCHED_AT = "usd_ngn_fetched_at"

    private const val REFRESH_INTERVAL_MS = 60L * 60 * 1000      // endpoint updates ~daily
    private const val STALE_LIMIT_MS = 24L * 60 * 60 * 1000      // beyond this, hide prices
    private const val RETRY_COOLDOWN_MS = 10_000L                // avoid hammering on offline failures

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var prefs: SharedPreferences? = null

    @Volatile
    private var rates: Map<String, BigDecimal> = emptyMap()

    @Volatile
    private var fetchedAt: Long = 0L

    @Volatile
    private var lastAttemptAt: Long = 0L

    @Volatile
    private var inFlight: Boolean = false

    private val _ratesFlow = MutableStateFlow<Map<String, BigDecimal>>(emptyMap())

    /** Reactive map of uppercase currency code -> USD conversion rate. */
    val ratesFlow: StateFlow<Map<String, BigDecimal>> = _ratesFlow.asStateFlow()

    private val _rateFlow = MutableStateFlow<BigDecimal?>(null)

    /** Reactive stream of the current USD -> NGN rate. */
    val rateFlow: StateFlow<BigDecimal?> = _rateFlow.asStateFlow()

    // Test hook allowing deterministic JVM tests without real HTTP calls.
    @Volatile
    internal var customRatesFetcher: (suspend () -> Map<String, BigDecimal>?)? = null

    /** Loads any non-stale persisted USD -> fiat rates so frame-1 conversion works immediately. */
    fun init(context: Context) {
        val storage = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs = storage
        val savedAt = storage.getLong(KEY_FETCHED_AT, 0L)
        if (!isWithinStaleLimit(savedAt)) return

        val savedMap = storage.getString(KEY_RATES_JSON, null)?.let { parsePersistedRates(it) }
        val loaded = if (!savedMap.isNullOrEmpty()) {
            savedMap
        } else {
            val legacyNgn = storage.getString(KEY_RATE, null)?.toBigDecimalOrNull()
            if (legacyNgn != null && legacyNgn > BigDecimal.ZERO) {
                mapOf(BASE to BigDecimal.ONE, CURRENCY to legacyNgn)
            } else {
                emptyMap()
            }
        }
        if (loaded.isNotEmpty()) {
            rates = loaded
            fetchedAt = savedAt
            _ratesFlow.value = loaded
            _rateFlow.value = loaded[CURRENCY]
        }
    }

    /** Last known USD -> NGN rate, or null if none has been fetched or the cached one is too old. */
    val currentRate: BigDecimal?
        get() = rateFor(CURRENCY)

    /** Last known USD -> [currencyCode] rate, or null if missing or stale. */
    fun rateFor(currencyCode: String): BigDecimal? {
        val code = currencyCode.uppercase(Locale.US)
        if (code == BASE) return BigDecimal.ONE
        val snapshot = activeRatesOrClear()
        return snapshot[code]
    }

    /** Reactive USD -> [currencyCode] rate stream that triggers a background refresh when subscribed. */
    fun rateFlowFor(currencyCode: String): Flow<BigDecimal?> {
        val code = currencyCode.uppercase(Locale.US)
        if (code == BASE) return flowOf(BigDecimal.ONE)
        return ratesFlow
            .onStart { ensureFresh() }
            .map { map ->
                if (isWithinStaleLimit(fetchedAt)) map[code] else null
            }
            .distinctUntilChanged()
    }

    /**
     * Fetches USD -> fiat FX rates in the background if missing or older than [REFRESH_INTERVAL_MS].
     * When [force] is true (e.g. pull-to-refresh or Tor connect), bypasses the failure retry cooldown.
     */
    fun ensureFresh(force: Boolean = false) {
        val now = System.currentTimeMillis()
        val hasValidCache = activeRatesOrClear().isNotEmpty()
        if (inFlight) return
        if (!force && hasValidCache && (now - fetchedAt) < REFRESH_INTERVAL_MS) return
        if (!force && !hasValidCache && (now - lastAttemptAt) < RETRY_COOLDOWN_MS) return

        inFlight = true
        lastAttemptAt = now
        scope.launch {
            try {
                val freshRates = withContext(Dispatchers.IO) {
                    val override = customRatesFetcher
                    if (override != null) override() else fetchFromProviders()
                }
                if (!freshRates.isNullOrEmpty()) {
                    applyRates(freshRates, System.currentTimeMillis())
                }
            } catch (_: Throwable) {
                // Keep any valid non-stale cached rates; callers re-trigger on refresh or reconnect.
            } finally {
                inFlight = false
            }
        }
    }

    /** True when [currencyCode] must be served by converting catalogue prices from USD. */
    fun handles(currencyCode: String): Boolean = currencyCode.equals(CURRENCY, ignoreCase = true)

    /** The currency to actually request from marketkit for [currencyCode]. */
    fun sourceCurrency(currencyCode: String): String = if (handles(currencyCode)) BASE else currencyCode

    private fun activeRatesOrClear(): Map<String, BigDecimal> {
        val snapshot = rates
        if (snapshot.isEmpty()) return emptyMap()
        return if (isWithinStaleLimit(fetchedAt)) {
            snapshot
        } else {
            rates = emptyMap()
            if (_ratesFlow.value.isNotEmpty()) _ratesFlow.value = emptyMap()
            if (_rateFlow.value != null) _rateFlow.value = null
            emptyMap()
        }
    }

    private fun applyRates(newRates: Map<String, BigDecimal>, timestamp: Long) {
        val normalized = buildMap {
            put(BASE, BigDecimal.ONE)
            for ((code, value) in newRates) {
                if (value > BigDecimal.ZERO) {
                    put(code.uppercase(Locale.US), value)
                }
            }
        }
        if (normalized.size <= 1) return

        rates = normalized
        fetchedAt = timestamp
        _ratesFlow.value = normalized
        _rateFlow.value = normalized[CURRENCY]

        prefs?.edit()?.apply {
            normalized[CURRENCY]?.let { putString(KEY_RATE, it.toPlainString()) }
            putString(KEY_RATES_JSON, serializeRates(normalized))
            putLong(KEY_FETCHED_AT, timestamp)
            apply()
        }
    }

    private fun serializeRates(map: Map<String, BigDecimal>): String {
        val obj = JsonObject()
        for ((code, value) in map) {
            obj.addProperty(code, value.toPlainString())
        }
        return obj.toString()
    }

    private fun parsePersistedRates(json: String): Map<String, BigDecimal>? = try {
        val obj = JsonParser.parseString(json).takeIf { it.isJsonObject }?.asJsonObject ?: return null
        buildMap {
            for ((key, element) in obj.entrySet()) {
                val value = element.takeIf { it.isJsonPrimitive }?.asString?.toBigDecimalOrNull()
                if (value != null && value > BigDecimal.ZERO) {
                    put(key.uppercase(Locale.US), value)
                }
            }
        }
    } catch (_: Throwable) {
        null
    }

    private fun isWithinStaleLimit(timestamp: Long): Boolean {
        if (timestamp <= 0L) return false
        val age = System.currentTimeMillis() - timestamp
        return age in 0 until STALE_LIMIT_MS
    }

    private fun fetchFromProviders(): Map<String, BigDecimal>? {
        for (provider in PROVIDERS) {
            val parsed = try {
                val request = Request.Builder()
                    .url(provider.url)
                    .get()
                    .build()
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) null
                    else response.body?.string()?.let(provider.parse)
                }
            } catch (_: Throwable) {
                null
            }
            if (!parsed.isNullOrEmpty() && parsed.containsKey(CURRENCY)) {
                return parsed
            }
        }
        return null
    }

    internal data class FxProvider(
        val url: String,
        val parse: (String) -> Map<String, BigDecimal>?,
    )

    internal fun parseOpenErApiRates(body: String): Map<String, BigDecimal>? {
        val root = JsonParser.parseString(body).takeIf { it.isJsonObject }?.asJsonObject ?: return null
        val result = root.get("result")?.takeIf { it.isJsonPrimitive }?.asString
        if (result != "success") return null
        val ratesObj = root.get("rates")?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        return extractPositiveRates(ratesObj)
    }

    internal fun parseFawazCurrencyApiRates(body: String): Map<String, BigDecimal>? {
        val root = JsonParser.parseString(body).takeIf { it.isJsonObject }?.asJsonObject ?: return null
        val usdObj = root.get("usd")?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        return extractPositiveRates(usdObj)
    }

    private fun extractPositiveRates(obj: JsonObject): Map<String, BigDecimal>? {
        val map = buildMap {
            for ((key, elem) in obj.entrySet()) {
                // Keep standard 3-letter ISO fiat codes so the cached map stays compact and clean.
                if (key.length != 3 || !key.all { it.isLetter() }) continue
                val value = try {
                    elem.takeIf { it.isJsonPrimitive }?.asBigDecimal
                } catch (_: Throwable) {
                    null
                }
                if (value != null && value > BigDecimal.ZERO) {
                    put(key.uppercase(Locale.US), value)
                }
            }
        }
        return map.takeIf { it.isNotEmpty() }
    }

    private val PROVIDERS = listOf(
        FxProvider("https://open.er-api.com/v6/latest/$BASE", ::parseOpenErApiRates),
        FxProvider("https://cdn.jsdelivr.net/npm/@fawazahmed0/currency-api@latest/v1/currencies/usd.json", ::parseFawazCurrencyApiRates),
        FxProvider("https://latest.currency-api.pages.dev/v1/currencies/usd.json", ::parseFawazCurrencyApiRates),
    )

    internal fun setRatesForTest(
        newRates: Map<String, BigDecimal>,
        timestamp: Long = System.currentTimeMillis(),
    ) {
        val normalized = newRates.entries
            .filter { it.value > BigDecimal.ZERO }
            .associate { it.key.uppercase(Locale.US) to it.value }
        rates = normalized
        fetchedAt = if (normalized.isNotEmpty()) timestamp else 0L
        lastAttemptAt = 0L
        inFlight = false
        val active = if (isWithinStaleLimit(timestamp)) normalized else emptyMap()
        _ratesFlow.value = active
        _rateFlow.value = active[CURRENCY]
    }

    internal fun resetForTest() {
        prefs = null
        customRatesFetcher = null
        rates = emptyMap()
        fetchedAt = 0L
        lastAttemptAt = 0L
        inFlight = false
        _ratesFlow.value = emptyMap()
        _rateFlow.value = null
    }
}
