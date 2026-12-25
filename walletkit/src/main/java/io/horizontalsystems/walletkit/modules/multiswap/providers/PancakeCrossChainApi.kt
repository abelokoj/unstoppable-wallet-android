package io.horizontalsystems.walletkit.modules.multiswap.providers

import com.google.gson.JsonObject
import io.horizontalsystems.walletkit.modules.multiswap.history.SwapStatus
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.POST
import retrofit2.http.Path
import retrofit2.http.Query
import retrofit2.http.Header
import retrofit2.http.Url
import java.math.BigInteger

internal interface PancakeCrossChainApi {
    @GET("v1/routes")
    suspend fun routes(): Routes

    @POST("v1/metadata")
    suspend fun quote(@Query("originChainId") origin: Long, @Query("destinationChainId") destination: Long,
                      @Query("inputToken") input: String, @Query("outputToken") output: String,
                      @Query("amount") amount: String, @Body body: JsonObject): PancakeBridgeQuote

    @POST("v1/metadata")
    suspend fun nonEvmQuote(@Query("originChainId") origin: Long, @Query("destinationChainId") destination: Long,
                           @Query("inputToken") input: String, @Query("outputToken") output: String,
                           @Query("amount") amount: String, @Body body: JsonObject): JsonObject

    @POST("v1/calldata")
    suspend fun calldata(@Body body: JsonObject): JsonObject

    @GET("https://pancakeswap.finance/api/pools/candidates")
    suspend fun pools(@Query("chainId") chain: Long, @Query("addressA") input: String,
                      @Query("addressB") output: String, @Query("type") type: String = "full",
                      @Query("protocol") protocols: String = "stable,v2,v3,infinityCl,infinityBin"): JsonObject

    @GET("https://hub-gateway.pancakeswap.com/v2/quote")
    suspend fun ammQuote(@Query("chainId") chain: Long, @Query("inputToken") input: String,
                         @Query("outputToken") output: String, @Query("amount") amount: String,
                         @Query("tradeType") tradeType: String = "exactIn",
                         @Query("protocol") protocols: String = "v2,v3,stableswap,infinityCl,infinityBin",
                         @Query("maxSplits") splits: Int = 3,
                         @Query("swapFeeBps") fee: Int = 0): JsonObject

    @POST
    suspend fun rpc(@Url url: String, @Header("Authorization") auth: String?, @Body request: JsonObject): JsonObject

    @GET("v1/status/{chain}")
    suspend fun rawStatus(@Path("chain") chain: String, @Query("txHash") hash: String,
                           @Query("type") type: String): JsonObject

    @GET("v1/status/{chain}")
    suspend fun status(@Path("chain") chain: String, @Query("txHash") hash: String,
                       @Query("type") type: String = "EVM"): PancakeBridgeStatus

    data class Routes(val routes: List<Route> = emptyList())
    data class Route(val originChainId: Long, val destinationChainId: Long,
                     val originToken: String, val destinationToken: String)
}

internal data class PancakeBridgeStatus(
    val status: String? = null,
    val originChainId: Long? = null,
    val destinationChainId: Long? = null,
    val transactionId: String? = null,
    val orderId: String? = null,
    val inputToken: String? = null,
    val outputToken: String? = null,
    val inputAmount: String? = null,
    val outputAmount: String? = null,
    val data: List<Command>? = null,
) {
    data class Command(val command: String? = null, val status: CommandStatus? = null, val metadata: Metadata? = null)
    data class CommandStatus(val code: String? = null)
    data class Metadata(val originChainId: Long? = null, val destinationChainId: Long? = null,
                        val bridgeStatus: String? = null, val depositTxHash: String? = null,
                        val fillTx: String? = null, val depositRefundTxHash: String? = null,
                        val chainId: Long? = null, val tx: String? = null)

    val outboundHash: String?
        get() {
            val chain = destinationChainId ?: return null
            val swapHash = data?.lastOrNull { it.command == "SWAP" && it.metadata?.chainId == chain }?.metadata?.tx
            return (swapHash ?: data?.singleOrNull { it.command == "BRIDGE" }?.metadata?.fillTx)?.takeIf { isHash(it, chain) }
        }

    val refundHash: String?
        get() {
            val chain = originChainId ?: return null
            return data?.singleOrNull { it.command == "BRIDGE" }?.metadata?.depositRefundTxHash
                ?.takeIf { isHash(it, chain) }
        }

    fun validatedStatus(hash: String, origin: Long, destination: Long, input: String, output: String,
                        amount: BigInteger, minimumOutput: BigInteger, expectedOrderId: String? = null): SwapStatus? {
        require(isHash(hash, origin) && transactionId.equals(hash, origin != PancakeNetworks.SOLANA)) {
            "Bridge status changed the transaction"
        }
        if (expectedOrderId != null && !orderId.isNullOrBlank()) {
            require(orderId.equals(expectedOrderId, true)) { "Bridge status changed the Across orderId" }
        }
        require(originChainId == origin && destinationChainId == destination)
        require(PancakeNonEvmQuote.sameAsset(origin, input, inputToken) && PancakeNonEvmQuote.sameAsset(destination, output, outputToken))
        require(PancakeCrossChainTransaction.uint(inputAmount) == amount)
        val commands = data?.takeIf { it.isNotEmpty() } ?: return null
        require(commands.all { it.command == "BRIDGE" || it.command == "SWAP" } && commands.size in 1..3)
        val bridge = commands.singleOrNull { it.command == "BRIDGE" } ?: return null
        val meta = bridge.metadata ?: return null
        require(meta.originChainId == origin && meta.destinationChainId == destination && meta.depositTxHash.equals(hash, origin != PancakeNetworks.SOLANA))
        if (meta.depositRefundTxHash?.takeIf { isHash(it, origin) } != null) return SwapStatus.Refunded
        val bridgeIndex = commands.indexOf(bridge)
        require(bridgeIndex <= 1 && commands.size - bridgeIndex - 1 <= 1)
        require(commands.take(bridgeIndex).all { it.command == "SWAP" && it.metadata?.chainId == origin })
        require(commands.drop(bridgeIndex + 1).all { it.command == "SWAP" && it.metadata?.chainId == destination })
        return when (status?.uppercase()) {
            "SUCCESS" -> if (commands.all { it.status?.code?.uppercase() == "SUCCESS" } &&
                meta.bridgeStatus.equals("filled", ignoreCase = true) && outboundHash != null
            ) {
                if (PancakeCrossChainTransaction.uint(outputAmount) >= minimumOutput) SwapStatus.Completed else SwapStatus.ActionRequired
            } else null
            "PARTIAL_SUCCESS", "FAILED" -> SwapStatus.ActionRequired
            "PENDING", "BRIDGE_PENDING" -> SwapStatus.Swapping
            else -> null
        }
    }

    private fun isHash(value: String, chain: Long) = if (chain == PancakeNetworks.SOLANA)
        value.matches(Regex("^[1-9A-HJ-NP-Za-km-z]{64,88}$")) else value.matches(Regex("^0x[0-9a-fA-F]{64}$"))

    companion object {
        private const val ERC20_TRANSFER_TOPIC =
            "0xddf252ad1be2c89b69c2b068fc378daa952ba7f163c4a11628f55a4df523b3ef"

        /**
         * Independently verifies an EVM destination receipt before accepting a hosted Completed
         * claim: requires a matching successful receipt (`status == 0x1`) and, for ERC-20 outputs
         * with a known recipient, sums non-removed Transfer logs to confirm at least [minimumOutput]
         * reached the recipient.
         */
        fun verifyEvmDestinationReceipt(
            receipt: JsonObject?,
            expectedHash: String,
            outputToken: String,
            recipient: String?,
            minimumOutput: BigInteger,
        ): SwapStatus {
            if (receipt == null) return SwapStatus.Swapping
            val txHash = receipt.get("transactionHash")?.takeIf { it.isJsonPrimitive }?.asString
            require(txHash.equals(expectedHash, true)) {
                "Destination receipt hash mismatch"
            }
            when (receipt.get("status")?.takeIf { it.isJsonPrimitive }?.asString?.lowercase()) {
                "0x0" -> return SwapStatus.ActionRequired
                "0x1" -> Unit
                else -> return SwapStatus.Swapping
            }
            val normalizedOutput = outputToken.lowercase()
            if (normalizedOutput != PancakeCrossChainTransaction.NATIVE &&
                recipient != null &&
                recipient.matches(Regex("^0x[0-9a-fA-F]{40}$"))
            ) {
                val expectedRecipientTopic = "0x" + "0".repeat(24) + recipient.removePrefix("0x").lowercase()
                val logs = receipt.get("logs")?.takeIf { it.isJsonArray }?.asJsonArray ?: return SwapStatus.ActionRequired
                var received = BigInteger.ZERO
                for (entry in logs) {
                    val log = entry.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                    val removed = log.get("removed")?.takeIf { it.isJsonPrimitive }?.asBoolean == true
                    if (removed) continue
                    val logAddress = log.get("address")?.takeIf { it.isJsonPrimitive }?.asString ?: continue
                    if (!logAddress.equals(normalizedOutput, true)) continue
                    val topics = log.get("topics")?.takeIf { it.isJsonArray }?.asJsonArray ?: continue
                    if (topics.size() != 3) continue
                    val topic0 = topics[0]?.takeIf { it.isJsonPrimitive }?.asString ?: continue
                    val topic2 = topics[2]?.takeIf { it.isJsonPrimitive }?.asString ?: continue
                    if (!topic0.equals(ERC20_TRANSFER_TOPIC, true)) continue
                    if (!topic2.equals(expectedRecipientTopic, true)) continue
                    val dataHex = log.get("data")?.takeIf { it.isJsonPrimitive }?.asString ?: continue
                    if (!dataHex.matches(Regex("^0x[0-9a-fA-F]{64}$"))) continue
                    received = received.add(dataHex.drop(2).toBigInteger(16))
                }
                if (received < minimumOutput) return SwapStatus.ActionRequired
            }
            return SwapStatus.Completed
        }

        /** Independently verifies an EVM refund receipt on the origin chain before reporting Refunded. */
        fun verifyEvmRefundReceipt(receipt: JsonObject?, expectedHash: String): SwapStatus {
            if (receipt == null) return SwapStatus.Swapping
            val txHash = receipt.get("transactionHash")?.takeIf { it.isJsonPrimitive }?.asString
            require(txHash.equals(expectedHash, true)) {
                "Refund receipt hash mismatch"
            }
            return when (receipt.get("status")?.takeIf { it.isJsonPrimitive }?.asString?.lowercase()) {
                "0x1" -> SwapStatus.Refunded
                "0x0" -> SwapStatus.ActionRequired
                else -> SwapStatus.Swapping
            }
        }
    }
}
