package io.horizontalsystems.walletkit.modules.approvals

import io.horizontalsystems.walletkit.modules.unlistedprice.EvmOnChainDexPriceService
import io.horizontalsystems.walletkit.modules.unlistedprice.EvmOnChainDexPriceService.Multicall3Result
import org.junit.Assert.*
import org.junit.Test
import java.math.BigInteger

class EvmApprovalMulticallTest {
    private val owner = "0x" + "11".repeat(20)
    private val spender = "0x" + "22".repeat(20)
    private val other = "0x" + "33".repeat(20)
    private val tokenContract = "0x" + "aa".repeat(20)
    private val nftContract = "0x" + "bb".repeat(20)
    private val colContract = "0x" + "cc".repeat(20)

    private fun wordBytes(hex64: String): ByteArray =
        EvmOnChainDexPriceService.hexToBytes("0x" + hex64.padStart(64, '0'))

    private fun uintWordBytes(value: BigInteger): ByteArray =
        wordBytes(value.toString(16))

    private fun addressWordBytes(address: String): ByteArray =
        wordBytes(ApprovalAbi.addressWord(address))

    @Test
    fun `encode and decode Multicall3 allowance checks handle active, zero, NFT transfer, and failed subcalls`() {
        val activeToken = ApprovalTarget(tokenContract, spender, ApprovalKind.Token)
        val zeroToken = ApprovalTarget(tokenContract, other, ApprovalKind.Token)
        val activeCollection = ApprovalTarget(colContract, spender, ApprovalKind.NftCollection)
        val badBoolCollection = ApprovalTarget(colContract, other, ApprovalKind.NftCollection)
        val activeNft = ApprovalTarget(nftContract, spender, ApprovalKind.Nft, "7")
        val transferredNft = ApprovalTarget(nftContract, other, ApprovalKind.Nft, "8")
        val failedToken = ApprovalTarget("0x" + "dd".repeat(20), spender, ApprovalKind.Token)

        val targets = listOf(
            activeToken,
            zeroToken,
            activeCollection,
            badBoolCollection,
            activeNft,
            transferredNft,
            failedToken,
        )
        val encoded = EvmApprovalAccessService.encodeAllowanceChecks(owner, targets)
        // 1+1+1+1+2+2+1 = 9 Multicall3 subcalls
        assertEquals(9, encoded.calls.size)
        assertEquals(targets.size, encoded.slices.size)

        val results = listOf(
            Multicall3Result(true, uintWordBytes(BigInteger("123456"))), // activeToken
            Multicall3Result(true, uintWordBytes(BigInteger.ZERO)), // zeroToken
            Multicall3Result(true, uintWordBytes(BigInteger.ONE)), // activeCollection
            Multicall3Result(true, uintWordBytes(BigInteger.TWO)), // badBoolCollection -> failed
            Multicall3Result(true, addressWordBytes(owner)), // activeNft ownerOf
            Multicall3Result(true, addressWordBytes(spender)), // activeNft getApproved
            Multicall3Result(true, addressWordBytes(other)), // transferredNft ownerOf (not owner)
            Multicall3Result(true, addressWordBytes(other)), // transferredNft getApproved
            Multicall3Result(false, ByteArray(0)), // failedToken
        )

        val decoded = EvmApprovalAccessService.decodeAllowanceCheckChunk(owner, targets, encoded.slices, results)
        assertEquals(
            listOf(
                ActiveApproval(activeToken, "123456"),
                ActiveApproval(activeCollection, "1"),
                ActiveApproval(activeNft, "1"),
            ),
            decoded.active,
        )
        assertEquals(listOf(zeroToken, transferredNft), decoded.inactive)
        assertEquals(listOf(badBoolCollection, failedToken), decoded.failed)
    }

    @Test
    fun `parseMetadataMulticall decodes ERC20 metadata and rejects out-of-range decimals`() {
        fun abiString(value: String): ByteArray {
            val utf8 = value.toByteArray(Charsets.UTF_8)
            val paddedLen = ((utf8.size + 31) / 32) * 32
            val out = ByteArray(64 + paddedLen)
            out[31] = 32
            out[63] = utf8.size.toByte()
            System.arraycopy(utf8, 0, out, 64, utf8.size)
            return out
        }

        val ok = EvmApprovalAccessService.parseMetadataMulticall(
            ApprovalKind.Token,
            listOf(
                Multicall3Result(true, abiString("Test Token")),
                Multicall3Result(true, abiString("TST")),
                Multicall3Result(true, uintWordBytes(BigInteger.valueOf(18))),
            ),
        )
        assertEquals(ApprovalAssetMetadata("Test Token", "TST", 18), ok)

        // Decimals > 255 must not truncate via toInt(); treated as null decimals safely.
        val hugeDecimals = EvmApprovalAccessService.parseMetadataMulticall(
            ApprovalKind.Token,
            listOf(
                Multicall3Result(true, abiString("Weird")),
                Multicall3Result(true, abiString("WRD")),
                Multicall3Result(true, uintWordBytes(BigInteger.ONE.shiftLeft(32).add(BigInteger.valueOf(18)))),
            ),
        )
        assertEquals(ApprovalAssetMetadata("Weird", "WRD", null), hugeDecimals)
    }

    @Test
    fun `approval scan Tor mode defaults to OnDemand and routes correctly`() {
        assertEquals(ApprovalScanTorMode.OnDemand, ApprovalScanTorMode.default)
        assertEquals(ApprovalScanTorMode.OnDemand, ApprovalScanTorMode.fromRaw(null))
        assertEquals(ApprovalScanTorMode.OnDemand, ApprovalScanTorMode.fromRaw("unknown"))
        assertEquals(ApprovalScanTorMode.FollowWalletTor, ApprovalScanTorMode.fromRaw("follow_wallet_tor"))

        assertTrue(EvmApprovalAccessService.approvalScanUsesTor(ApprovalScanTorMode.OnDemand, fullTorEnabled = false))
        assertTrue(EvmApprovalAccessService.approvalScanUsesTor(ApprovalScanTorMode.OnDemand, fullTorEnabled = true))
        assertFalse(EvmApprovalAccessService.approvalScanUsesTor(ApprovalScanTorMode.FollowWalletTor, fullTorEnabled = false))
        assertTrue(EvmApprovalAccessService.approvalScanUsesTor(ApprovalScanTorMode.FollowWalletTor, fullTorEnabled = true))
    }
}
