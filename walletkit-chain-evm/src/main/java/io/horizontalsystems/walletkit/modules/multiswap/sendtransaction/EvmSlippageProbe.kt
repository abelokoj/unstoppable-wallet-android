package io.horizontalsystems.walletkit.modules.multiswap.sendtransaction

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.horizontalsystems.marketkit.models.BlockchainType
import io.horizontalsystems.walletkit.core.App
import io.horizontalsystems.walletkit.core.managers.requirePriceHttpProxy
import io.horizontalsystems.walletkit.modules.multiswap.settings.SwapTransactionSlippageViewModel
import io.horizontalsystems.walletkit.modules.settings.privacy.tor.TorStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode
import java.util.concurrent.TimeUnit

/**
 * Measures the actual buy/sell slippage required for Uniswap V2 / PancakeSwap V2 / QuickSwap
 * swaps using read-only `eth_call` probes over the user's configured EVM RPC (and Tor HTTP
 * tunnel when Tor is enabled). Makes zero third-party API requests.
 */
object EvmSlippageProbe {

    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    private val BUFFER_PERCENT = BigDecimal.ONE
    private val HUNDRED = BigDecimal("100")
    private val TEN_THOUSAND = BigInteger.valueOf(10_000L)

    // Primary batch candidates (<= 20 entries to respect strict RPC batch limits):
    // exact 1% steps from 1%..15% (1-request exact detection for normal & auto-capped taxes),
    // followed by coarse steps up to 49% refined to exact 1% when needed.
    internal val CANDIDATE_PERCENTS = listOf(
        BigDecimal("1"),
        BigDecimal("2"),
        BigDecimal("3"),
        BigDecimal("4"),
        BigDecimal("5"),
        BigDecimal("6"),
        BigDecimal("7"),
        BigDecimal("8"),
        BigDecimal("9"),
        BigDecimal("10"),
        BigDecimal("11"),
        BigDecimal("12"),
        BigDecimal("13"),
        BigDecimal("14"),
        BigDecimal("15"),
        BigDecimal("20"),
        BigDecimal("25"),
        BigDecimal("30"),
        BigDecimal("40"),
        BigDecimal("49"),
    )

    // Full 1% integer ladder (1%..49%) used by single-call binary search fallback.
    private val FULL_INTEGER_PERCENTS = (1..49).map { BigDecimal(it) }

    // Exact-input V2 router selectors mapped to the byte offset of `amountOutMin` in calldata.
    private val V2_AMOUNT_OUT_MIN_OFFSETS = mapOf(
        "7ff36ab5" to 4,  // swapExactETHForTokens
        "b6f9de95" to 4,  // swapExactETHForTokensSupportingFeeOnTransferTokens
        "38ed1739" to 36, // swapExactTokensForTokens
        "5c11d795" to 36, // swapExactTokensForTokensSupportingFeeOnTransferTokens
        "18cbafe5" to 36, // swapExactTokensForETH
        "791ac947" to 36, // swapExactTokensForETHSupportingFeeOnTransferTokens
    )

    private val baseClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    internal enum class CallOutcome {
        SUCCEEDED,
        REVERTED,
        TRANSPORT_ERROR,
    }

    /** Returns the byte offset of `amountOutMin` for supported V2 exact-input selectors, or null. */
    internal fun amountOutMinOffset(input: ByteArray): Int? {
        if (input.size < 4 + 32 * 4) return null
        val selector = input.copyOfRange(0, 4).toHexNoPrefix()
        val offset = V2_AMOUNT_OUT_MIN_OFFSETS[selector] ?: return null
        if (input.size < offset + 32) return null
        return offset
    }

    /** Produces a copy of [input] with the 32-byte `amountOutMin` word at [offset] replaced. */
    internal fun withAmountOutMin(input: ByteArray, offset: Int, newAmountOutMin: BigInteger): ByteArray {
        require(newAmountOutMin >= BigInteger.ZERO && newAmountOutMin.bitLength() <= 256)
        val out = input.copyOf()
        val word = newAmountOutMin.toUnsigned32Bytes()
        word.copyInto(out, destinationOffset = offset)
        return out
    }

    /** Computes `amountOutMin` raw units for a given [nominalAmountOutRaw] and [slippagePercent]. */
    internal fun minOutForSlippage(nominalAmountOutRaw: BigInteger, slippagePercent: BigDecimal): BigInteger {
        if (nominalAmountOutRaw <= BigInteger.ZERO) return BigInteger.ZERO
        val bps = slippagePercent.movePointRight(2).setScale(0, RoundingMode.CEILING).toBigInteger()
        val keepBps = (TEN_THOUSAND - bps).max(BigInteger.ONE)
        return (nominalAmountOutRaw * keepBps / TEN_THOUSAND).max(BigInteger.ONE)
    }

    /**
     * Resolves the nominal (pre-slippage) raw output amount either from [expectedAmountOut] or by
     * inverting the `amountOutMin` word already encoded inside [input].
     */
    internal fun resolveNominalOutRaw(
        input: ByteArray,
        offset: Int,
        currentSlippage: BigDecimal,
        expectedAmountOut: BigDecimal?,
        outputDecimals: Int,
    ): BigInteger? {
        if (expectedAmountOut != null && expectedAmountOut > BigDecimal.ZERO && outputDecimals in 0..36) {
            val raw = expectedAmountOut.movePointRight(outputDecimals)
                .setScale(0, RoundingMode.DOWN)
                .toBigInteger()
            if (raw > BigInteger.ZERO) return raw
        }
        val encodedMin = BigInteger(1, input.copyOfRange(offset, offset + 32))
        if (encodedMin <= BigInteger.ZERO) return null
        val denom = HUNDRED - currentSlippage
        if (denom <= BigDecimal.ZERO) return encodedMin
        return encodedMin.toBigDecimal()
            .multiply(HUNDRED)
            .divide(denom, 0, RoundingMode.CEILING)
            .toBigInteger()
            .max(encodedMin)
    }

    suspend fun probe(
        blockchainType: BlockchainType,
        fromAddress: String,
        transactionData: EvmTransactionData,
        currentSlippage: BigDecimal,
        expectedAmountOut: BigDecimal?,
        outputDecimals: Int,
    ): SlippageProbeResult = withContext(Dispatchers.IO) {
        val offset = amountOutMinOffset(transactionData.input)
            ?: return@withContext SlippageProbeResult.UnsupportedOrUnavailable
        val nominalOutRaw = resolveNominalOutRaw(
            transactionData.input,
            offset,
            currentSlippage,
            expectedAmountOut,
            outputDecimals,
        ) ?: return@withContext SlippageProbeResult.UnsupportedOrUnavailable

        val syncSource = App.evmSyncSourceManager.getHttpSyncSource(blockchainType)
            ?: return@withContext SlippageProbeResult.UnsupportedOrUnavailable
        val torEnabled = App.torKitManager.isTorEnabled
        if (torEnabled &&
            (App.torKitManager.torStatusFlow.value != TorStatus.Connected ||
                App.torKitManager.priceTorStatusFlow.value != TorStatus.Connected)
        ) {
            return@withContext SlippageProbeResult.UnsupportedOrUnavailable
        }

        val client = if (torEnabled) {
            val proxy = try {
                App.torKitManager.requirePriceHttpProxy()
            } catch (_: Exception) {
                return@withContext SlippageProbeResult.UnsupportedOrUnavailable
            }
            baseClient.newBuilder().proxy(proxy).build()
        } else {
            baseClient
        }
        val rpcUrl = syncSource.uri.toString()
        val authHeader = syncSource.auth?.let { Credentials.basic("", it) }
        val valueHex = "0x" + transactionData.value.toString(16)

        probeWithExecutor(
            input = transactionData.input,
            offset = offset,
            nominalOutRaw = nominalOutRaw,
            currentSlippage = currentSlippage,
            batchExecutor = { calldatas ->
                executeBatchEthCall(client, rpcUrl, authHeader, fromAddress, transactionData.to, valueHex, calldatas)
            },
            singleExecutor = { calldata ->
                executeSingleEthCall(client, rpcUrl, authHeader, fromAddress, transactionData.to, valueHex, calldata)
            },
        )
    }

    /**
     * Core probe algorithm separated from HTTP transport for deterministic unit testing.
     * Runs a single JSON-RPC batch first (exact 1% granularity across 1%..15%, with one tiny
     * refinement batch if a >15% coarse step passes so every tax 1%..49% resolves to exact
     * integer tax + 1%). If the RPC rejects batches, falls back to binary search over 1..49%.
     */
    internal suspend fun probeWithExecutor(
        input: ByteArray,
        offset: Int,
        nominalOutRaw: BigInteger,
        currentSlippage: BigDecimal,
        batchExecutor: suspend (List<ByteArray>) -> List<CallOutcome>?,
        singleExecutor: suspend (ByteArray) -> CallOutcome,
    ): SlippageProbeResult {
        val candidates = CANDIDATE_PERCENTS.filter { it > currentSlippage }
        if (candidates.isEmpty()) return SlippageProbeResult.ExceedsMaxSlippage

        val calldatas = candidates.map { pct ->
            withAmountOutMin(input, offset, minOutForSlippage(nominalOutRaw, pct))
        }

        val batchOutcomes = batchExecutor(calldatas)
        if (batchOutcomes != null && batchOutcomes.size == candidates.size) {
            val firstSuccessIdx = batchOutcomes.indexOfFirst { it == CallOutcome.SUCCEEDED }
            if (firstSuccessIdx >= 0) {
                val coarsePassing = candidates[firstSuccessIdx]
                val lowerBoundInt = if (firstSuccessIdx > 0) {
                    candidates[firstSuccessIdx - 1].toInt()
                } else {
                    currentSlippage.setScale(0, RoundingMode.FLOOR).toInt().coerceAtLeast(0)
                }
                val upperInt = coarsePassing.toInt()
                if (upperInt - lowerBoundInt > 1) {
                    val refinePercents = ((lowerBoundInt + 1) until upperInt)
                        .map { BigDecimal(it) }
                        .filter { it > currentSlippage }
                    if (refinePercents.isNotEmpty()) {
                        val refineCalldatas = refinePercents.map { pct ->
                            withAmountOutMin(input, offset, minOutForSlippage(nominalOutRaw, pct))
                        }
                        val refineOutcomes = batchExecutor(refineCalldatas)
                        if (refineOutcomes != null && refineOutcomes.size == refinePercents.size) {
                            val refineHit = refineOutcomes.indexOfFirst { it == CallOutcome.SUCCEEDED }
                            if (refineHit >= 0) {
                                return detectedResult(refinePercents[refineHit])
                            }
                        }
                    }
                }
                return detectedResult(coarsePassing)
            }
            return interpretBatchOutcomes(candidates, batchOutcomes)
        }

        // Fallback: binary search over 1..49% with single eth_call requests (<= 6 calls max).
        val fullCandidates = FULL_INTEGER_PERCENTS.filter { it > currentSlippage }
        if (fullCandidates.isEmpty()) return SlippageProbeResult.ExceedsMaxSlippage
        val fullCalldatas = fullCandidates.map { pct ->
            withAmountOutMin(input, offset, minOutForSlippage(nominalOutRaw, pct))
        }

        val highestOutcome = singleExecutor(fullCalldatas.last())
        when (highestOutcome) {
            CallOutcome.TRANSPORT_ERROR -> return SlippageProbeResult.UnsupportedOrUnavailable
            CallOutcome.REVERTED -> return SlippageProbeResult.ExceedsMaxSlippage
            CallOutcome.SUCCEEDED -> Unit
        }

        var low = 0
        var high = fullCandidates.lastIndex
        while (low < high) {
            val mid = (low + high) ushr 1
            when (singleExecutor(fullCalldatas[mid])) {
                CallOutcome.SUCCEEDED -> high = mid
                CallOutcome.REVERTED -> low = mid + 1
                CallOutcome.TRANSPORT_ERROR -> return SlippageProbeResult.UnsupportedOrUnavailable
            }
        }
        return detectedResult(fullCandidates[low])
    }

    internal fun interpretBatchOutcomes(
        candidates: List<BigDecimal>,
        outcomes: List<CallOutcome>,
    ): SlippageProbeResult {
        val firstSuccessIdx = outcomes.indexOfFirst { it == CallOutcome.SUCCEEDED }
        if (firstSuccessIdx >= 0) {
            return detectedResult(candidates[firstSuccessIdx])
        }
        if (outcomes.all { it == CallOutcome.REVERTED }) {
            return SlippageProbeResult.ExceedsMaxSlippage
        }
        return SlippageProbeResult.UnsupportedOrUnavailable
    }

    private fun detectedResult(minimumPassing: BigDecimal): SlippageProbeResult.Detected {
        val recommended = (minimumPassing + BUFFER_PERCENT)
            .min(SwapTransactionSlippageViewModel.MAX_SLIPPAGE)
        return SlippageProbeResult.Detected(
            minimumPassingPercent = minimumPassing,
            recommendedPercent = recommended,
        )
    }

    private fun executeBatchEthCall(
        client: OkHttpClient,
        rpcUrl: String,
        authHeader: String?,
        from: String,
        to: String,
        valueHex: String,
        calldatas: List<ByteArray>,
    ): List<CallOutcome>? {
        val batch = JsonArray()
        calldatas.forEachIndexed { index, data ->
            batch.add(ethCallRpcObject(index + 1, from, to, valueHex, data))
        }
        val bodyText = postRpc(client, rpcUrl, authHeader, batch.toString()) ?: return null
        return try {
            val parsed = JsonParser.parseString(bodyText)
            if (!parsed.isJsonArray) return null
            val byId = HashMap<Int, JsonObject>(calldatas.size)
            for (elem in parsed.asJsonArray) {
                if (!elem.isJsonObject) continue
                val obj = elem.asJsonObject
                val id = obj.get("id")?.takeIf { it.isJsonPrimitive }?.asInt ?: continue
                byId[id] = obj
            }
            if (byId.size != calldatas.size) return null
            (1..calldatas.size).map { id -> classifyRpcResponse(byId[id]!!) }
        } catch (_: Exception) {
            null
        }
    }

    private fun executeSingleEthCall(
        client: OkHttpClient,
        rpcUrl: String,
        authHeader: String?,
        from: String,
        to: String,
        valueHex: String,
        calldata: ByteArray,
    ): CallOutcome {
        val reqObj = ethCallRpcObject(1, from, to, valueHex, calldata)
        val bodyText = postRpc(client, rpcUrl, authHeader, reqObj.toString())
            ?: return CallOutcome.TRANSPORT_ERROR
        return try {
            val parsed = JsonParser.parseString(bodyText)
            if (!parsed.isJsonObject) return CallOutcome.TRANSPORT_ERROR
            classifyRpcResponse(parsed.asJsonObject)
        } catch (_: Exception) {
            CallOutcome.TRANSPORT_ERROR
        }
    }

    private fun classifyRpcResponse(obj: JsonObject): CallOutcome {
        val error = obj.get("error")?.takeIf { it.isJsonObject }?.asJsonObject
        if (error != null) {
            val message = error.get("message")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
            val code = error.get("code")?.takeIf { it.isJsonPrimitive }?.asInt
            // Standard EVM execution revert codes: 3 (execution reverted) or -32000 with revert message.
            return if (code == 3 ||
                message.contains("revert", ignoreCase = true) ||
                message.contains("insufficient", ignoreCase = true) ||
                message.contains(": k", ignoreCase = true) ||
                message.contains("too little", ignoreCase = true)
            ) {
                CallOutcome.REVERTED
            } else {
                CallOutcome.TRANSPORT_ERROR
            }
        }
        val result = obj.get("result")
        return if (result != null && !result.isJsonNull) CallOutcome.SUCCEEDED else CallOutcome.TRANSPORT_ERROR
    }

    private fun ethCallRpcObject(
        id: Int,
        from: String,
        to: String,
        valueHex: String,
        calldata: ByteArray,
    ): JsonObject = JsonObject().apply {
        addProperty("jsonrpc", "2.0")
        addProperty("id", id)
        addProperty("method", "eth_call")
        add("params", JsonArray().apply {
            add(JsonObject().apply {
                addProperty("from", from)
                addProperty("to", to)
                addProperty("value", valueHex)
                addProperty("data", "0x" + calldata.toHexNoPrefix())
            })
            add("latest")
        })
    }

    private fun postRpc(
        client: OkHttpClient,
        rpcUrl: String,
        authHeader: String?,
        jsonBody: String,
    ): String? {
        val request = Request.Builder()
            .url(rpcUrl)
            .apply { if (authHeader != null) header("Authorization", authHeader) }
            .post(jsonBody.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) null else response.body.string()
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun ByteArray.toHexNoPrefix(): String {
        val chars = CharArray(size * 2)
        val hex = "0123456789abcdef"
        for (i in indices) {
            val v = this[i].toInt() and 0xFF
            chars[i * 2] = hex[v ushr 4]
            chars[i * 2 + 1] = hex[v and 0x0F]
        }
        return String(chars)
    }

    private fun BigInteger.toUnsigned32Bytes(): ByteArray {
        val raw = toByteArray()
        val out = ByteArray(32)
        val srcStart = if (raw.size > 32 && raw[0] == 0.toByte()) raw.size - 32 else 0
        val length = (raw.size - srcStart).coerceAtMost(32)
        raw.copyInto(out, destinationOffset = 32 - length, startIndex = srcStart, endIndex = srcStart + length)
        return out
    }
}
