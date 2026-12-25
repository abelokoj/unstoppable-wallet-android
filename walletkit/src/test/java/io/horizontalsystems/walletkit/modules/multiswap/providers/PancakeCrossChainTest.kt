package io.horizontalsystems.walletkit.modules.multiswap.providers

import com.google.gson.Gson
import com.google.gson.JsonObject
import io.horizontalsystems.walletkit.modules.multiswap.history.SwapStatus
import org.junit.Assert.*
import org.junit.Test
import org.web3j.utils.Numeric
import java.math.BigInteger

class PancakeCrossChainTest {
    private val owner = "0x1111111111111111111111111111111111111111"
    private val gson = Gson()
    private fun fixture(kind: String): JsonObject = gson.fromJson(
        javaClass.classLoader!!.getResource("pancake-crosschain-$kind.json")!!.readText(), JsonObject::class.java
    )
    private fun quote(kind: String = "erc20") = gson.fromJson(fixture(kind).get("metadata"), PancakeBridgeQuote::class.java)
    private fun validate(q: PancakeBridgeQuote, now: Long = quote().bridgeTransactionData!!.quoteTimestamp!! + 5) =
        q.validated(8453, 42161, quote().inputToken!!, quote().outputToken!!, BigInteger("100000000"), now)

    @Test fun `local ERC20 transaction matches public service except empty Permit2 data`() {
        assertEncoding("erc20")
    }

    @Test fun `native ETH bridge unwraps on destination and attaches exact native value`() {
        assertEncoding("native")
    }

    private fun assertEncoding(kind: String) {
        val q = quote(kind)
        val inputToken = requireNotNull(q.inputToken)
        val outputToken = requireNotNull(q.outputToken)
        val amountRaw = requireNotNull(q.amount).toBigInteger()
        val data = q.validated(8453, 42161, inputToken, outputToken, amountRaw,
            q.bridgeTransactionData!!.quoteTimestamp!! + 5)
        val built = PancakeCrossChainTransaction.build(8453, 42161, inputToken, outputToken,
            amountRaw, data, owner, owner)
        val reference = fixture(kind).getAsJsonObject("calldata").getAsJsonObject("transactionData")
        assertEquals(reference.get("router").asString.lowercase(), built.to.lowercase())
        // Captured API calldata includes an unused Permit2 struct. The wallet uses ordinary approve/transferFrom.
        val wire = Numeric.hexStringToByteArray(reference.get("calldata").asString)
        val orderStart = 4 + BigInteger(1, wire.copyOfRange(4, 36)).intValueExact()
        val permitStart = orderStart + BigInteger(1, wire.copyOfRange(orderStart + 96, orderStart + 128)).intValueExact()
        val withoutPermit = wire.copyOfRange(0, permitStart) + ByteArray(32)
        assertArrayEquals(withoutPermit, built.input)
        assertEquals(if (kind == "native") amountRaw else BigInteger.ZERO, built.value)
    }

    @Test fun `rejects a quote for changed chains tokens or input amount`() {
        val q = quote()
        listOf(q.copy(originChainId = 1), q.copy(destinationChainId = 56),
            q.copy(inputToken = owner), q.copy(outputToken = owner), q.copy(amount = "99999999"),
            q.copy(supported = false), q.copy(isAmountTooLow = true), q.copy(bridgeTransactionData = null)
        ).forEach { bad -> assertThrows(IllegalArgumentException::class.java) { validate(bad) } }
    }

    @Test fun `rejects stale future expired and excessively long quotes`() {
        val q = quote()
        val b = q.bridgeTransactionData!!
        val now = b.quoteTimestamp!! + 5
        validate(q.copy(bridgeTransactionData = b.copy(quoteTimestamp = now - 180)), now)
        listOf(b.copy(quoteTimestamp = now - 301), b.copy(quoteTimestamp = now + 31),
            b.copy(fillDeadline = now), b.copy(fillDeadline = now + 21601),
            b.copy(exclusivityDeadline = -1), b.copy(exclusiveRelayer = "0x1234")
        ).forEach { bad -> assertThrows(IllegalArgumentException::class.java) { validate(q.copy(bridgeTransactionData = bad), now) } }
    }

    @Test fun `rejects invalid amounts fees and deposit limits`() {
        val q = quote()
        val b = q.bridgeTransactionData!!
        listOf(b.copy(outputAmount = "0"), b.copy(outputAmount = "-1"),
            b.copy(outputAmount = BigInteger.ONE.shiftLeft(256).toString()),
            b.copy(totalRelayFee = "-1"), b.copy(totalRelayFee = "100000000"),
            b.copy(totalRelayFee = null)
        ).forEach { bad -> assertThrows(IllegalArgumentException::class.java) { validate(q.copy(bridgeTransactionData = bad)) } }
        assertThrows(IllegalArgumentException::class.java) { validate(q.copy(limits = q.limits!!.copy(minDeposit = "100000001"))) }
        assertThrows(IllegalArgumentException::class.java) { validate(q.copy(limits = q.limits!!.copy(maxDeposit = "99999999"))) }
    }

    @Test fun `accepts live gateway metadata without limits block and still rejects unsupported quotes`() {
        val liveJson = """
            {
              "supported": true,
              "amount": "50000000000000000",
              "inputToken": "0x2170ed0880ac9a755fd29b2688956bd959f933f8",
              "originChainId": 56,
              "outputToken": "0x0000000000000000000000000000000000000000",
              "destinationChainId": 1,
              "expectedFillTimeSec": "10",
              "isAmountTooLow": false,
              "bridgeTransactionData": {
                "exclusiveRelayer": "0x0000000000000000000000000000000000000000",
                "exclusivityDeadline": 0,
                "quoteTimestamp": 1798181765,
                "fillDeadline": 1798184165,
                "outputAmount": "49818966632787839",
                "totalRelayFee": "74850564585891"
              },
              "across": {
                "expectedOutputAmount": "49925149435414109",
                "minOutputAmount": "49868835468256096",
                "totalFee": "74850564585891",
                "expiresAt": 1798184165
              }
            }
        """.trimIndent()
        val parsed = gson.fromJson(liveJson, PancakeBridgeQuote::class.java)
        assertNull(parsed.limits)
        val validated = parsed.validated(
            origin = 56,
            destination = 1,
            input = "0x2170ed0880ac9a755fd29b2688956bd959f933f8",
            output = PancakeCrossChainTransaction.NATIVE,
            requestedAmount = BigInteger("50000000000000000"),
            now = 1798181770L,
        )
        assertEquals("49818966632787839", validated.outputAmount)

        val outOfBoundsJson = """{"supported":false,"reason":"Amount is outside the bridge limits"}"""
        val outOfBounds = gson.fromJson(outOfBoundsJson, PancakeBridgeQuote::class.java)
        assertThrows(IllegalArgumentException::class.java) {
            outOfBounds.validated(56, 1, "0x2170ed0880ac9a755fd29b2688956bd959f933f8", PancakeCrossChainTransaction.NATIVE, BigInteger("1000"), 1798181770L)
        }
    }

    @Test fun `validates and rebuilds Across V5 calldata and rejects tampered escrow parameters`() {
        val orderIdHex = "0x76e02dde18b296e1c2b1e75e85554124f82f501f265088ce7a0b79ae60ea8969"
        val escrow = "0xc3c54deb984e847949cb0400e0bada8103e1f069"
        val baseWeth = "0x4200000000000000000000000000000000000006"
        val arbWeth = "0x82aF49447D8a07e3bd95BD0d56f35241523fBab1"
        val amount = BigInteger("50000000000000000")
        val now = 1798182000L
        val validUntil = now + 3600L

        fun buildServerCalldata(
            witnessHex: String = orderIdHex,
            escrowToken: String = baseWeth,
            escrowAmount: BigInteger = amount,
            selectorHex: String = "0x1e04ce08",
            adapter: String = PancakeSwapCalldata.ACROSS_V5_ADAPTER,
            spender: String = escrow,
            callTarget: String = escrow,
            refund: String = owner,
            dstRecipient: String = owner,
            recipientMessage: ByteArray = byteArrayOf(),
        ): String {
            val witnessBytes = Numeric.hexStringToByteArray(witnessHex)
            val storeArgs = org.web3j.abi.FunctionEncoder.encodeConstructor(
                listOf(
                    org.web3j.abi.datatypes.generated.Bytes32(witnessBytes),
                    org.web3j.abi.datatypes.Address(escrowToken),
                    org.web3j.abi.datatypes.generated.Uint256(escrowAmount),
                )
            )
            val storeCall = Numeric.hexStringToByteArray(selectorHex) + Numeric.hexStringToByteArray(storeArgs)
            val v5Struct = org.web3j.abi.datatypes.DynamicStruct(
                org.web3j.abi.datatypes.Address(spender),
                org.web3j.abi.datatypes.Address(callTarget),
                org.web3j.abi.datatypes.DynamicBytes(storeCall),
                org.web3j.abi.datatypes.generated.Bytes32(Numeric.hexStringToByteArray(orderIdHex)),
                org.web3j.abi.datatypes.generated.Uint256(validUntil),
            )
            val v5Bytes = Numeric.hexStringToByteArray(org.web3j.abi.FunctionEncoder.encodeConstructor(listOf(v5Struct)))
            fun b32(addr: String) = org.web3j.abi.datatypes.generated.Bytes32(ByteArray(12) + Numeric.hexStringToByteArray(addr))
            val bridgeStruct = org.web3j.abi.datatypes.DynamicStruct(
                b32(PancakeCrossChainTransaction.NATIVE),
                b32(arbWeth),
                org.web3j.abi.datatypes.generated.Uint256(amount),
                org.web3j.abi.datatypes.generated.Uint256(BigInteger("49910781217631551")),
                org.web3j.abi.datatypes.Address(refund),
                org.web3j.abi.datatypes.Address(adapter),
                org.web3j.abi.datatypes.DynamicBytes(v5Bytes),
                org.web3j.abi.datatypes.generated.Uint256(42161L),
                b32(dstRecipient),
                org.web3j.abi.datatypes.DynamicBytes(recipientMessage),
            )
            val bridgeBytes = Numeric.hexStringToByteArray(org.web3j.abi.FunctionEncoder.encodeConstructor(listOf(bridgeStruct)))
            class Cmd(c: Long, d: ByteArray) : org.web3j.abi.datatypes.DynamicStruct(
                org.web3j.abi.datatypes.generated.Uint256(c),
                org.web3j.abi.datatypes.DynamicBytes(d),
            )
            val orderStruct = org.web3j.abi.datatypes.DynamicStruct(
                b32(PancakeCrossChainTransaction.NATIVE),
                org.web3j.abi.datatypes.generated.Uint256(amount),
                org.web3j.abi.datatypes.DynamicArray(Cmd::class.java, listOf(Cmd(1, bridgeBytes))),
                org.web3j.abi.datatypes.DynamicBytes(byteArrayOf(1, 2, 3, 4)), // non-empty Permit2 to verify local strip
            )
            return org.web3j.abi.FunctionEncoder.encode(
                org.web3j.abi.datatypes.Function("send", listOf(orderStruct), emptyList())
            )
        }

        val bridgeData = PancakeBridgeQuote.BridgeData(
            outputAmount = "49810000000000000",
            totalRelayFee = "89218782368449",
            exclusiveRelayer = PancakeCrossChainTransaction.NATIVE,
            exclusivityDeadline = 0L,
            quoteTimestamp = now - 2L,
            fillDeadline = now + 2400L,
        )
        val meta = PancakeAcrossV5Meta(
            orderId = orderIdHex,
            originValidUntil = validUntil,
            outputAmount = "49910781217631551",
            minOutputAmount = "49872047894895220",
            originRefundAddress = owner,
        )
        val order = PancakeSwapOrder(
            origin = 8453L,
            destination = 42161L,
            inputToken = PancakeCrossChainTransaction.NATIVE,
            outputToken = PancakeCrossChainTransaction.NATIVE,
            amount = amount,
            bridgeInput = PancakeCrossChainTransaction.NATIVE,
            bridgeOutput = PancakeCrossChainTransaction.NATIVE,
            bridgeAmount = amount,
            bridgeData = bridgeData,
            sourceSwap = null,
            destinationSwap = null,
            senderAddress = owner,
            recipientAddress = owner,
            now = now,
            acrossV5 = meta,
        )

        val validCalldata = buildServerCalldata()
        val checks = PancakeCrossChainTransaction.routerChecks(order, validCalldata)
        assertEquals(3, checks.size)
        val built = PancakeCrossChainTransaction.buildWithSwaps(order, validCalldata, checks)
        assertEquals(amount, built.value)
        assertTrue(built.input.size < Numeric.hexStringToByteArray(validCalldata).size) // Permit2 stripped

        // Dynamic adapter rotation: a newly deployed AcrossAdapter address requires on-chain registry verification
        val rotatedAdapter = "0x3333333333333333333333333333333333333333"
        val rotatedCalldata = buildServerCalldata(adapter = rotatedAdapter)
        val rotatedChecks = PancakeCrossChainTransaction.routerChecks(order, rotatedCalldata)
        assertEquals(3, rotatedChecks.size)
        assertEquals(rotatedAdapter, rotatedChecks[0].router)
        assertEquals(rotatedAdapter, rotatedChecks[1].custodian)
        assertEquals(rotatedAdapter, rotatedChecks[2].custodian)
        // Refuses to build if on-chain checks were not verified or were verified for a different adapter
        assertThrows(IllegalArgumentException::class.java) {
            PancakeCrossChainTransaction.buildWithSwaps(order, rotatedCalldata, emptyList())
        }
        assertThrows(IllegalArgumentException::class.java) {
            PancakeCrossChainTransaction.buildWithSwaps(order, rotatedCalldata, checks)
        }
        assertEquals(amount, PancakeCrossChainTransaction.buildWithSwaps(order, rotatedCalldata, rotatedChecks).value)

        // Destination unwrap message emits a 4th on-chain check verifying dstAdapter on destination XChainSender
        class DestCmd(c: Long, d: ByteArray) : org.web3j.abi.datatypes.DynamicStruct(
            org.web3j.abi.datatypes.generated.Uint256(c),
            org.web3j.abi.datatypes.DynamicBytes(d),
        )
        val unwrapPayload = Numeric.hexStringToByteArray(
            org.web3j.abi.FunctionEncoder.encodeConstructor(
                listOf(
                    org.web3j.abi.datatypes.Address(owner),
                    org.web3j.abi.datatypes.generated.Uint256(BigInteger("49810000000000000")),
                )
            )
        )
        val destMsgBytes = Numeric.hexStringToByteArray(
            org.web3j.abi.FunctionEncoder.encodeConstructor(
                listOf(
                    org.web3j.abi.datatypes.DynamicArray(DestCmd::class.java, listOf(DestCmd(5L, unwrapPayload))),
                    org.web3j.abi.datatypes.Address(owner),
                )
            )
        )
        val destAdapterCalldata = buildServerCalldata(
            dstRecipient = rotatedAdapter,
            recipientMessage = destMsgBytes,
        )
        val destChecks = PancakeCrossChainTransaction.routerChecks(order, destAdapterCalldata)
        assertEquals(4, destChecks.size)
        assertEquals(42161L, destChecks.last().chainId)
        assertEquals(rotatedAdapter, destChecks.last().router)

        // Reject tampered witness, wrong token, wrong amount, forbidden selector, wrong refund, self/sender adapter, or stranded direct recipient
        val originSender = PancakeCrossChainTransaction.chain(8453L).sender
        listOf(
            buildServerCalldata(witnessHex = "0x" + "9".repeat(64)),
            buildServerCalldata(escrowToken = arbWeth),
            buildServerCalldata(escrowAmount = amount.add(BigInteger.ONE)),
            buildServerCalldata(selectorHex = "0x095ea7b3"),
            buildServerCalldata(refund = "0x2222222222222222222222222222222222222222"),
            buildServerCalldata(adapter = originSender),
            buildServerCalldata(adapter = owner),
            buildServerCalldata(adapter = "0x" + "0".repeat(39) + "2"),
            buildServerCalldata(spender = PancakeSwapCalldata.ACROSS_V5_ADAPTER),
            buildServerCalldata(callTarget = originSender),
            buildServerCalldata(dstRecipient = PancakeSwapCalldata.ACROSS_V5_ADAPTER, recipientMessage = byteArrayOf()),
            buildServerCalldata(dstRecipient = owner, recipientMessage = destMsgBytes),
        ).forEach { bad ->
            assertThrows(IllegalArgumentException::class.java) {
                PancakeCrossChainTransaction.routerChecks(order, bad)
            }
        }
    }

    @Test fun `builder rejects reserved recipients unsupported chains and non integral input`() {
        val q = quote()
        val b = validate(q)
        for (recipient in listOf(PancakeCrossChainTransaction.NATIVE, "0x" + "0".repeat(39) + "1", "0x1234")) {
            assertThrows(IllegalArgumentException::class.java) {
                PancakeCrossChainTransaction.build(8453, 42161, q.inputToken!!, q.outputToken!!,
                    q.amount!!.toBigInteger(), b, owner, recipient)
            }
        }
        assertThrows(IllegalArgumentException::class.java) { PancakeCrossChainTransaction.chain(137) }
        assertThrows(ArithmeticException::class.java) {
            PancakeCrossChainTransaction.rawAmount("1.0000001".toBigDecimal(), 6)
        }
        assertThrows(IllegalArgumentException::class.java) { PancakeCrossChainTransaction.rawAmount(BigInteger.ONE.shiftLeft(256).toBigDecimal(), 0) }
    }

    @Test fun `status needs matching transaction chains assets and a confirmed fill`() {
        val s = status()
        assertEquals(SwapStatus.Completed, map(s))
        val v5OrderId = "0xabdcc53fde3b7fd4ec24927e94e5c2c86a98b77d9c361364c83cef4225eaf34f"
        val v5Status = s.copy(
            orderId = v5OrderId,
            data = listOf(s.data!!.single().let { it.copy(metadata = it.metadata!!.copy(bridgeStatus = "FILLED")) }),
        )
        assertEquals(SwapStatus.Completed, map(v5Status, v5OrderId))
        assertThrows(IllegalArgumentException::class.java) {
            map(v5Status, "0x" + "f".repeat(64))
        }
        assertNull(map(s.copy(status = "NEW_UNKNOWN_STATUS")))
        for (bad in listOf(s.copy(transactionId = "0x" + "b".repeat(64)), s.copy(originChainId = 1),
            s.copy(destinationChainId = 56), s.copy(inputToken = owner), s.copy(outputToken = owner))) {
            assertThrows(IllegalArgumentException::class.java) { map(bad) }
        }
        assertNull(map(s.copy(data = emptyList())))
        assertNull(map(s.copy(data = listOf(s.data.single().copy(status = PancakeBridgeStatus.CommandStatus("PENDING"))))))
        assertEquals(SwapStatus.ActionRequired, map(s.copy(status = "PARTIAL_SUCCESS")))
        assertEquals(SwapStatus.ActionRequired, map(s.copy(outputAmount = "1")))
        assertEquals(SwapStatus.Swapping, map(s.copy(status = "BRIDGE_PENDING")))
    }

    private fun status(): PancakeBridgeStatus = gson.fromJson("""
        {"status":"SUCCESS","originChainId":8453,"destinationChainId":42161,
         "transactionId":"0x${"a".repeat(64)}","inputToken":"${quote().inputToken}",
         "outputToken":"${quote().outputToken}","inputAmount":"100000000","outputAmount":"99978844",
         "data":[{"command":"BRIDGE","status":{"code":"SUCCESS"},"metadata":{
           "originChainId":8453,"destinationChainId":42161,"bridgeStatus":"filled",
           "depositTxHash":"0x${"a".repeat(64)}","fillTx":"0x${"c".repeat(64)}"}}]}
    """.trimIndent(), PancakeBridgeStatus::class.java)

    private fun map(s: PancakeBridgeStatus, expectedOrderId: String? = null) = s.validatedStatus(
        "0x" + "a".repeat(64), 8453, 42161,
        requireNotNull(quote().inputToken), requireNotNull(quote().outputToken),
        BigInteger("100000000"), BigInteger("99978844"), expectedOrderId
    )

    @Test fun `destination receipt verification checks status and ERC20 transfer amount`() {
        val fillHash = "0x" + "c".repeat(64)
        val token = quote().outputToken!!
        val recipient = owner
        val otherRecipient = "0x2222222222222222222222222222222222222222"
        val otherToken = "0x3333333333333333333333333333333333333333"
        val minOut = BigInteger("99978844")

        assertEquals(
            SwapStatus.Swapping,
            PancakeBridgeStatus.verifyEvmDestinationReceipt(null, fillHash, token, recipient, minOut)
        )
        assertEquals(
            SwapStatus.Completed,
            PancakeBridgeStatus.verifyEvmDestinationReceipt(
                receipt(fillHash, "0x1", listOf(transferLog(token, recipient, minOut))),
                fillHash, token, recipient, minOut
            )
        )
        // Multiple split fills summing to >= minimumOutput
        assertEquals(
            SwapStatus.Completed,
            PancakeBridgeStatus.verifyEvmDestinationReceipt(
                receipt(fillHash, "0x1", listOf(
                    transferLog(token, recipient, BigInteger("50000000")),
                    transferLog(token, recipient, BigInteger("49978844")),
                )),
                fillHash, token, recipient, minOut
            )
        )
        // Under-delivered, wrong recipient, wrong token, removed log, or reverted tx -> ActionRequired
        assertEquals(
            SwapStatus.ActionRequired,
            PancakeBridgeStatus.verifyEvmDestinationReceipt(
                receipt(fillHash, "0x1", listOf(transferLog(token, recipient, minOut.subtract(BigInteger.ONE)))),
                fillHash, token, recipient, minOut
            )
        )
        assertEquals(
            SwapStatus.ActionRequired,
            PancakeBridgeStatus.verifyEvmDestinationReceipt(
                receipt(fillHash, "0x1", listOf(transferLog(token, otherRecipient, minOut))),
                fillHash, token, recipient, minOut
            )
        )
        assertEquals(
            SwapStatus.ActionRequired,
            PancakeBridgeStatus.verifyEvmDestinationReceipt(
                receipt(fillHash, "0x1", listOf(transferLog(otherToken, recipient, minOut))),
                fillHash, token, recipient, minOut
            )
        )
        assertEquals(
            SwapStatus.ActionRequired,
            PancakeBridgeStatus.verifyEvmDestinationReceipt(
                receipt(fillHash, "0x1", listOf(transferLog(token, recipient, minOut, removed = true))),
                fillHash, token, recipient, minOut
            )
        )
        assertEquals(
            SwapStatus.ActionRequired,
            PancakeBridgeStatus.verifyEvmDestinationReceipt(
                receipt(fillHash, "0x0", listOf(transferLog(token, recipient, minOut))),
                fillHash, token, recipient, minOut
            )
        )
        // Native destination asset succeeds on status == 0x1 without ERC-20 logs
        assertEquals(
            SwapStatus.Completed,
            PancakeBridgeStatus.verifyEvmDestinationReceipt(
                receipt(fillHash, "0x1", emptyList()),
                fillHash, PancakeCrossChainTransaction.NATIVE, recipient, minOut
            )
        )
        // Receipt hash mismatch is rejected
        assertThrows(IllegalArgumentException::class.java) {
            PancakeBridgeStatus.verifyEvmDestinationReceipt(
                receipt("0x" + "d".repeat(64), "0x1", listOf(transferLog(token, recipient, minOut))),
                fillHash, token, recipient, minOut
            )
        }
    }

    @Test fun `refund receipt verification and refundHash extraction`() {
        val refundHash = "0x" + "e".repeat(64)
        val base = status()
        assertNull(base.refundHash)
        val cmd = base.data!!.single()
        val meta = requireNotNull(cmd.metadata)
        val refunded = base.copy(
            data = listOf(cmd.copy(
                metadata = meta.copy(depositRefundTxHash = refundHash)
            ))
        )
        assertEquals(refundHash, refunded.refundHash)
        assertEquals(SwapStatus.Refunded, map(refunded))

        val badRefund = base.copy(
            data = listOf(cmd.copy(
                metadata = meta.copy(depositRefundTxHash = "not-a-hash")
            ))
        )
        assertNull(badRefund.refundHash)

        assertEquals(SwapStatus.Swapping, PancakeBridgeStatus.verifyEvmRefundReceipt(null, refundHash))
        assertEquals(SwapStatus.Refunded, PancakeBridgeStatus.verifyEvmRefundReceipt(receipt(refundHash, "0x1", emptyList()), refundHash))
        assertEquals(SwapStatus.ActionRequired, PancakeBridgeStatus.verifyEvmRefundReceipt(receipt(refundHash, "0x0", emptyList()), refundHash))
        assertThrows(IllegalArgumentException::class.java) {
            PancakeBridgeStatus.verifyEvmRefundReceipt(receipt("0x" + "f".repeat(64), "0x1", emptyList()), refundHash)
        }
    }

    private fun receipt(txHash: String, statusHex: String, logs: List<String>): JsonObject = gson.fromJson(
        """{"transactionHash":"$txHash","status":"$statusHex","logs":[${logs.joinToString(",")}]}""",
        JsonObject::class.java
    )

    private fun transferLog(token: String, to: String, amount: BigInteger, removed: Boolean = false): String {
        val transferTopic = "0xddf252ad1be2c89b69c2b068fc378daa952ba7f163c4a11628f55a4df523b3ef"
        val fromTopic = "0x" + "0".repeat(24) + "4".repeat(40)
        val toTopic = "0x" + "0".repeat(24) + to.removePrefix("0x").lowercase()
        val dataHex = "0x" + amount.toString(16).padStart(64, '0')
        return """{"address":"$token","topics":["$transferTopic","$fromTopic","$toTopic"],"data":"$dataHex","removed":$removed}"""
    }
}
