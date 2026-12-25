package io.horizontalsystems.walletkit.modules.multiswap.providers

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.math.BigDecimal
import java.math.BigInteger
import java.util.concurrent.TimeUnit

/**
 * Opt-in read-only live upstream canary (`OPENSWAP_LIVE_CANARY=true`).
 *
 * Normal local and pull-request unit tests skip this suite automatically so builds remain 100%
 * offline and never make network requests from developer workstations. Scheduled GitHub Actions
 * executes it on ephemeral runners using synthetic addresses only (zero private keys, zero user
 * wallet addresses, zero funds) to detect upstream PancakeSwap or Relay schema/contract upgrades
 * the day they ship.
 */
class LiveSwapCanaryTest {
    private val gson = Gson()
    private val dummyEvm = "0x1111111111111111111111111111111111111111"
    private val dummySolana = "6uzPkC5fsHgBwZLjpDjMgryfnioXo6uGEbMbEGVNk2GR"
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(45, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .addInterceptor { chain ->
            chain.proceed(chain.request().newBuilder().header("User-Agent", "OpenSwap").build())
        }
        .build()

    private val pancakeApi: PancakeCrossChainApi = Retrofit.Builder()
        .baseUrl("https://cross-chain.pancakeswap.com/gateway/api/")
        .client(http)
        .addConverterFactory(GsonConverterFactory.create())
        .build()
        .create(PancakeCrossChainApi::class.java)

    private val fallbackRpcs = mapOf(
        1L to listOf("https://cloudflare-eth.com", "https://eth.drpc.org", "https://rpc.ankr.com/eth"),
        56L to listOf("https://bsc-dataseed.binance.org", "https://bsc-dataseed1.defibit.io", "https://bsc.drpc.org"),
        8453L to listOf("https://mainnet.base.org", "https://base.drpc.org"),
        42161L to listOf("https://arb1.arbitrum.io/rpc", "https://arbitrum.drpc.org"),
    )

    private fun requireCanaryEnabled() {
        val enabled = System.getProperty("openswapLiveCanary") == "true" ||
            System.getenv("OPENSWAP_LIVE_CANARY") == "true"
        assumeTrue(
            "Skipped offline; pass -PopenswapLiveCanary=true to run live upstream swap canary",
            enabled,
        )
    }

    private suspend fun <T> withRetry(label: String, attempts: Int = 3, block: suspend () -> T): T {
        var lastError: Throwable? = null
        repeat(attempts) { attempt ->
            try {
                return block()
            } catch (e: Throwable) {
                lastError = e
                if (attempt + 1 < attempts) {
                    delay(2000L * (attempt + 1))
                }
            }
        }
        throw AssertionError("Canary check '$label' failed after $attempts attempts: ${lastError?.message}", lastError)
    }

    private suspend fun rpcRead(chainId: Long, call: PancakePoolCall): String {
        val urls = fallbackRpcs.getValue(chainId)
        var last: Throwable? = null
        for (url in urls) {
            try {
                val reqObj = JsonObject().apply {
                    addProperty("jsonrpc", "2.0")
                    addProperty("id", 1)
                    addProperty("method", "eth_call")
                    add("params", JsonArray().apply {
                        add(JsonObject().apply {
                            addProperty("to", call.address)
                            addProperty("data", call.data)
                        })
                        add("latest")
                    })
                }
                val resp = pancakeApi.rpc(url, null, reqObj)
                if (!resp.has("error")) {
                    val result = resp.get("result")?.takeUnless { it.isJsonNull }?.asString
                    if (result != null) return result
                }
            } catch (e: Throwable) {
                last = e
            }
        }
        throw IllegalStateException("All fallback RPCs failed on chain $chainId", last)
    }

    private suspend fun rpcGasPrice(chainId: Long): BigInteger {
        for (url in fallbackRpcs.getValue(chainId)) {
            try {
                val reqObj = JsonObject().apply {
                    addProperty("jsonrpc", "2.0")
                    addProperty("id", 1)
                    addProperty("method", "eth_gasPrice")
                    add("params", JsonArray())
                }
                val resp = pancakeApi.rpc(url, null, reqObj)
                val hex = resp.get("result")?.takeUnless { it.isJsonNull }?.asString
                if (hex != null && hex.startsWith("0x")) {
                    return hex.drop(2).toBigInteger(16)
                }
            } catch (_: Throwable) {
            }
        }
        return BigInteger.valueOf(1_000_000_000L)
    }

    private suspend fun ammQuote(chain: Long, input: String, output: String, amount: BigInteger): PancakeAmmQuote {
        val protocols = if (chain == 56L) "stable,v2,v3,infinityCl,infinityBin" else "v2,v3"
        val pools = requireNotNull(pancakeApi.pools(chain, input, output, protocols = protocols).getAsJsonArray("data")) {
            "Missing PancakeSwap pool catalog on chain $chain"
        }
        val gasPrice = rpcGasPrice(chain)
        return PancakeNativeQuoteEngine { call -> rpcRead(chain, call) }
            .quote(chain, input, output, amount, gasPrice, pools)
    }

    private suspend fun buildSwapCommand(leg: PancakeEvmPlanner.Leg, bps: Int): JsonObject {
        val chainId = leg.quote.chainId
        val states = mutableMapOf<PancakePoolCall, String>()
        suspend fun reads(calls: List<PancakePoolCall>) {
            for (batch in calls.filterNot { states.containsKey(it) }.chunked(6)) coroutineScope {
                batch.map { call ->
                    async {
                        try { call to rpcRead(chainId, call) } catch (_: Exception) { null }
                    }
                }.awaitAll().filterNotNull().forEach { (call, res) -> states[call] = res }
            }
        }
        reads(leg.quote.stateCalls)
        reads(leg.quote.additionalStateCalls(states))
        return JsonObject().apply {
            addProperty("command", "SWAP")
            add("data", JsonObject().apply {
                addProperty("originChainId", leg.quote.chainId)
                add("trade", leg.quote.asTrade(leg.minimum, states))
                addProperty("slippageTolerance", bps)
            })
        }
    }

    private suspend fun verifyPancakeEvmRoute(
        routes: List<PancakeCrossChainApi.Route>,
        origin: Long,
        destination: Long,
        inputToken: String,
        outputToken: String,
        amountRaw: BigInteger,
        knownDecimals: Map<Pair<Long, String>, Int> = emptyMap(),
    ) {
        val decimalsCache = knownDecimals.entries.associate { (k, v) -> (k.first to k.second.lowercase()) to v }.toMutableMap()
        val planner = PancakeEvmPlanner(
            routes = routes,
            swapQuote = { chain, from, to, value -> ammQuote(chain, from, to, value) },
            bridgeQuote = { fromChain, toChain, from, to, value, body ->
                pancakeApi.quote(fromChain, toChain, from, to, value.toString(), body)
            },
            swapCommand = { leg, bps -> buildSwapCommand(leg, bps) },
            tokenDecimals = { chain, token ->
                val key = chain to token.lowercase()
                decimalsCache[key] ?: if (token == PancakeCrossChainTransaction.NATIVE) {
                    18
                } else {
                    val res = rpcRead(chain, PancakePoolCall(token, "0x313ce567"))
                    res.drop(2).toBigInteger(16).intValueExact().also { decimalsCache[key] = it }
                }
            },
        )
        val quoted = planner.quote(origin, destination, inputToken, outputToken, amountRaw, BigDecimal.ONE, dummyEvm)
        assertTrue(quoted.expectedOutput > BigInteger.ZERO && quoted.minimumOutput > BigInteger.ZERO)

        val spender = PancakeCrossChainTransaction.chain(origin).sender
        val commands = JsonArray()
        quoted.source?.let { commands.add(buildSwapCommand(it, quoted.slippageBps)) }
        commands.add(JsonObject().apply {
            addProperty("command", "BRIDGE")
            add("data", JsonObject().apply {
                addProperty("inputToken", quoted.bridgeInput)
                addProperty("outputToken", quoted.bridgeOutput)
                addProperty("inputAmount", quoted.bridgeAmount.toString())
                addProperty("originChainId", origin)
                addProperty("destinationChainId", destination)
                addProperty("originChainRecipient", dummyEvm)
                addProperty("minOutputAmount", quoted.bridge.bridgeTransactionData!!.outputAmount)
                add("bridgeTransactionData", gson.toJsonTree(quoted.bridge.bridgeTransactionData))
            })
        })
        quoted.destination?.let { commands.add(buildSwapCommand(it, quoted.slippageBps)) }

        val response = pancakeApi.calldata(JsonObject().apply {
            addProperty("inputToken", inputToken)
            addProperty("outputToken", outputToken)
            addProperty("inputAmount", amountRaw.toString())
            addProperty("originChainId", origin)
            addProperty("destinationChainId", destination)
            addProperty("recipientOnDestChain", dummyEvm)
            addProperty("type", "EVM")
            add("commands", commands)
        })
        val txObj = requireNotNull(response.getAsJsonObject("transactionData"))
        assertEquals(spender.lowercase(), txObj.get("router").asString.lowercase())
        val serverCalldata = requireNotNull(txObj.get("calldata")?.asString)
        val acrossV5 = PancakeSwapCalldata.parseAcrossV5Meta(response)

        fun PancakeEvmPlanner.Leg.expectation() = PancakeSwapExpectation(
            quote.chainId, quote.inputToken, quote.outputToken, quote.amountIn, minimum, quote.raw
        )
        val order = PancakeSwapOrder(
            origin = origin,
            destination = destination,
            inputToken = inputToken,
            outputToken = outputToken,
            amount = amountRaw,
            bridgeInput = quoted.bridgeInput,
            bridgeOutput = quoted.bridgeOutput,
            bridgeAmount = quoted.bridgeAmount,
            bridgeData = quoted.bridge.bridgeTransactionData!!,
            sourceSwap = quoted.source?.expectation(),
            destinationSwap = quoted.destination?.expectation(),
            senderAddress = dummyEvm,
            recipientAddress = dummyEvm,
            now = System.currentTimeMillis() / 1000,
            acrossV5 = acrossV5,
        )
        val checks = PancakeCrossChainTransaction.routerChecks(order, serverCalldata)
        assertTrue("Expected on-chain whitelist checks", checks.isNotEmpty())
        for (check in checks) {
            val res = rpcRead(check.chainId, PancakePoolCall(check.custodian, check.calldata))
            assertTrue(
                "On-chain whitelist check failed on chain ${check.chainId} (${check.custodian} -> ${check.router}): $res",
                res.matches(Regex("^0x[0-9a-fA-F]{64}$")) && res.drop(2).toBigInteger(16) == BigInteger.ONE,
            )
        }
        val built = PancakeCrossChainTransaction.buildWithSwaps(order, serverCalldata, checks)
        assertEquals(spender.lowercase(), built.to.lowercase())
    }

    @Test fun `live PancakeSwap EVM cross-chain quotes calldata and on-chain whitelists remain compatible`() {
        requireCanaryEnabled()
        runBlocking {
            val routes = withRetry("pancake-v1-routes") {
                pancakeApi.routes().routes.filter {
                    it.originChainId != PancakeNetworks.SOLANA &&
                        it.destinationChainId != PancakeNetworks.SOLANA &&
                        PancakeNetworks.ids.containsValue(it.originChainId) &&
                        PancakeNetworks.ids.containsValue(it.destinationChainId)
                }
            }
            assertTrue("PancakeSwap v1/routes returned no supported EVM pairs", routes.isNotEmpty())

            // 1. Source AMM swap + Across bridge (BSC BNB -> Ethereum ETH)
            withRetry("pancake-evm-source-swap-bsc-bnb-to-eth") {
                verifyPancakeEvmRoute(
                    routes = routes,
                    origin = 56L,
                    destination = 1L,
                    inputToken = PancakeCrossChainTransaction.NATIVE,
                    outputToken = PancakeCrossChainTransaction.NATIVE,
                    amountRaw = BigInteger("100000000000000000"), // 0.1 BNB
                )
            }

            // 2. Direct Across bridge without AMM legs (Base ETH -> Arbitrum ETH)
            withRetry("pancake-evm-direct-base-eth-to-arb-eth") {
                verifyPancakeEvmRoute(
                    routes = routes,
                    origin = 8453L,
                    destination = 42161L,
                    inputToken = PancakeCrossChainTransaction.NATIVE,
                    outputToken = PancakeCrossChainTransaction.NATIVE,
                    amountRaw = BigInteger("30000000000000000"), // 0.03 ETH
                )
            }

            // 3. Bridge + Destination AMM swap (Base ETH -> Arbitrum USDC)
            withRetry("pancake-evm-dest-swap-base-eth-to-arb-usdc") {
                val arbUsdc = "0xaf88d065e77c8cc2239327c5edb3a432268e5831"
                verifyPancakeEvmRoute(
                    routes = routes,
                    origin = 8453L,
                    destination = 42161L,
                    inputToken = PancakeCrossChainTransaction.NATIVE,
                    outputToken = arbUsdc,
                    amountRaw = BigInteger("30000000000000000"), // 0.03 ETH
                    knownDecimals = mapOf((42161L to arbUsdc) to 6),
                )
            }
        }
    }

    @Test fun `live PancakeSwap Solana cross-chain quote schema remains compatible`() {
        requireCanaryEnabled()
        runBlocking {
            withRetry("pancake-nonevm-bsc-bnb-to-sol") {
                val amountRaw = BigInteger("100000000000000000") // 0.1 BNB
                val raw = pancakeApi.nonEvmQuote(
                    origin = 56L,
                    destination = PancakeNetworks.SOLANA,
                    input = PancakeCrossChainTransaction.NATIVE,
                    output = PancakeNetworks.SOL,
                    amount = amountRaw.toString(),
                    body = JsonObject().apply {
                        addProperty("type", "NON-EVM")
                        addProperty("slippageTolerance", 100)
                        addProperty("user", dummyEvm)
                        addProperty("recipientOnDestChain", dummySolana)
                    },
                )
                val parsed = PancakeNonEvmQuote.parse(
                    raw = raw,
                    origin = 56L,
                    destination = PancakeNetworks.SOLANA,
                    input = PancakeCrossChainTransaction.NATIVE,
                    output = PancakeNetworks.SOL,
                    amount = amountRaw,
                    slippageBps = 100,
                )
                assertTrue(parsed.amountOut > BigInteger.ZERO && parsed.minimumOut > BigInteger.ZERO)
            }
        }
    }

    @Test fun `live Relay direct cross-chain quotes and deposit calldata remain compatible with synthetic address`() {
        requireCanaryEnabled()
        runBlocking {
            fun postRelayQuote(request: RelayApi.QuoteRequest): RelayApi.QuoteResponse {
                val body = gson.toJson(request).toRequestBody(jsonMedia)
                val req = Request.Builder().url("https://api.relay.link/quote/v2").post(body).build()
                http.newCall(req).execute().use { resp ->
                    val payload = resp.body?.string().orEmpty()
                    check(resp.isSuccessful) { "Relay HTTP ${resp.code}: ${payload.take(200)}" }
                    return gson.fromJson(payload, RelayApi.QuoteResponse::class.java)
                }
            }

            // 1. Native deposit (BSC BNB -> Ethereum ETH)
            withRetry("relay-native-bsc-bnb-to-eth") {
                val req = RelayApi.QuoteRequest(
                    user = dummyEvm,
                    originChainId = 56L,
                    destinationChainId = 1L,
                    originCurrency = RelayDepositTransaction.NATIVE,
                    destinationCurrency = RelayDepositTransaction.NATIVE,
                    amount = "100000000000000000",
                    recipient = dummyEvm,
                    refundTo = dummyEvm,
                    slippageTolerance = "100",
                    explicitDeposit = true,
                    usePermit = false,
                )
                val resp = postRelayQuote(req)
                RelayQuoteValidation.validate(resp, req, 18, 18)
                val tx = RelayQuoteValidation.deposit(resp, 56L, RelayDepositTransaction.NATIVE, BigInteger("100000000000000000"), dummyEvm)
                assertEquals(RelayDepositTransaction.DEPOSITORY, tx.to.lowercase())
            }

            // 2. ERC-20 deposit (BSC USDT -> Ethereum ETH)
            withRetry("relay-erc20-bsc-usdt-to-eth") {
                val bscUsdt = "0x55d398326f99059ff775485246999027b3197955"
                val req = RelayApi.QuoteRequest(
                    user = dummyEvm,
                    originChainId = 56L,
                    destinationChainId = 1L,
                    originCurrency = bscUsdt,
                    destinationCurrency = RelayDepositTransaction.NATIVE,
                    amount = "100000000000000000000",
                    recipient = dummyEvm,
                    refundTo = dummyEvm,
                    slippageTolerance = "100",
                    explicitDeposit = true,
                    usePermit = false,
                )
                val resp = postRelayQuote(req)
                RelayQuoteValidation.validate(resp, req, 18, 18)
                val tx = RelayQuoteValidation.deposit(resp, 56L, bscUsdt, BigInteger("100000000000000000000"), dummyEvm)
                assertEquals(RelayDepositTransaction.DEPOSITORY, tx.to.lowercase())
            }
        }
    }
}
