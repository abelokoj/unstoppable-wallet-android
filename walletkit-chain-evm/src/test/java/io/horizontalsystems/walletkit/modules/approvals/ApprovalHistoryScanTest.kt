package io.horizontalsystems.walletkit.modules.approvals

import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ApprovalHistoryScanTest {
    private val owner = "0x" + "11".repeat(20)
    private val other = "0x" + "22".repeat(20)
    private fun tx(n: Int, block: Long) = ApprovalHistoryTransaction("0x" + n.toString(16).padStart(64, '0'), block)

    @Test fun `a cold scan fetches remote pages and keeps its snapshot stable while new blocks arrive`() = runBlocking {
        val scan = ApprovalHistoryScan(pageSize = 2)
        val requests = mutableListOf<Pair<Long, Int>>()
        val checked = mutableListOf<ApprovalHistoryTransaction>()
        val first = listOf(tx(1, 100), tx(2, 90))
        scan.scan(100, { head, page -> requests += head to page; first }, { checked += it }) {}
        assertFalse(scan.complete)
        scan.scan(120, { head, page -> requests += head to page; listOf(tx(3, 10)) }, { checked += it }) {}
        assertEquals(listOf(100L to 1, 100L to 2), requests)
        assertEquals(listOf(tx(1, 100), tx(2, 90), tx(3, 10)), checked)
        assertTrue(scan.complete)
        assertEquals(100L, scan.head)
    }

    @Test fun `a failed receipt keeps the same page and retries only unfinished transactions`() = runBlocking {
        val scan = ApprovalHistoryScan(pageSize = 3)
        val rows = listOf(tx(1, 100), tx(2, 90))
        val attempts = mutableListOf<Int>()
        var shouldFail = true
        val read: suspend (ApprovalHistoryTransaction) -> Unit = {
            val n = it.hash.takeLast(2).toInt(16)
            attempts += n
            if (n == 2 && shouldFail) error("receipt unavailable")
        }
        try { scan.scan(100, { _, _ -> rows }, read) {}; fail("Expected receipt failure") }
        catch (_: IllegalStateException) { }
        assertFalse(scan.complete)
        shouldFail = false
        scan.scan(110, { _, _ -> error("The unfinished page must be retained") }, read) {}
        assertEquals(listOf(1, 2, 2), attempts)
        assertTrue(scan.complete)
    }

    @Test fun `provider errors are never treated as empty history`() {
        for (message in listOf("NOTOK", "No transactions found")) {
            val invalid = JsonParser.parseString("""{"status":"0","message":"$message","result":"rate limited"}""").asJsonObject
            assertThrows(IllegalArgumentException::class.java) { parseApprovalHistory(invalid, owner, 100, 50) }
        }
        val empty = JsonParser.parseString("""{"status":"0","message":"No transactions found","result":[]}""").asJsonObject
        assertTrue(parseApprovalHistory(empty, owner, 100, 50).isEmpty())
    }

    @Test fun `history is bound to the requested owner block range and transaction identity`() {
        fun response(from: String = owner, block: String = "90", hash: String = tx(1, 90).hash) =
            JsonParser.parseString("""{"status":"1","message":"OK","result":[{"hash":"$hash","blockNumber":"$block","from":"$from","to":"$other"}]}""").asJsonObject
        assertEquals(listOf(tx(1, 90)), parseApprovalHistory(response(), owner, 100, 50))
        assertThrows(IllegalArgumentException::class.java) { parseApprovalHistory(response(from = other), owner, 100, 50) }
        assertThrows(IllegalArgumentException::class.java) { parseApprovalHistory(response(block = "101"), owner, 100, 50) }
        assertThrows(IllegalArgumentException::class.java) { parseApprovalHistory(response(hash = "0x1"), owner, 100, 50) }
    }
    @Test fun `history follows optional Tor and fails closed when selected Tor is unavailable`() {
        assertFalse(approvalHistoryUsesTor(false, false))
        assertFalse(approvalHistoryUsesTor(false, true))
        assertTrue(approvalHistoryUsesTor(true, true))
        assertThrows(ApprovalHistoryTorRequired::class.java) { approvalHistoryUsesTor(true, false) }
    }

    @Test fun `parseApprovalHistory skips failed transactions and plain native transfers while keeping contract calls`() {
        val json = JsonParser.parseString(
            """
            {
              "status": "1",
              "message": "OK",
              "result": [
                {"hash":"${tx(1, 100).hash}","blockNumber":"100","from":"$owner","to":"$other","input":"0x095ea7b30000","isError":"0","txreceipt_status":"1"},
                {"hash":"${tx(2, 95).hash}","blockNumber":"95","from":"$owner","to":"$other","input":"0x","isError":"0","txreceipt_status":"1"},
                {"hash":"${tx(3, 90).hash}","blockNumber":"90","from":"$owner","to":"$other","input":"0x095ea7b30000","isError":"1","txreceipt_status":"0"},
                {"hash":"${tx(4, 85).hash}","blockNumber":"85","from":"$owner","to":"$other"}
              ]
            }
            """.trimIndent(),
        ).asJsonObject
        val parsed = parseApprovalHistory(json, owner, 100, 50)
        assertEquals(listOf(true, false, false, true), parsed.map { it.mayEmitApproval })
    }

    @Test fun `scanBatched skips non-approval transactions and batches contract calls cleanly`() = runBlocking {
        val scan = ApprovalHistoryScan(pageSize = 5)
        val rows = listOf(
            ApprovalHistoryTransaction(tx(1, 100).hash, 100, mayEmitApproval = false),
            ApprovalHistoryTransaction(tx(2, 95).hash, 95, mayEmitApproval = true),
            ApprovalHistoryTransaction(tx(3, 90).hash, 90, mayEmitApproval = false),
            ApprovalHistoryTransaction(tx(4, 85).hash, 85, mayEmitApproval = true),
        )
        val batches = mutableListOf<List<String>>()
        scan.scanBatched(100, { _, _ -> rows }, batchSize = 2, readReceipts = { batch ->
            batches += batch.map { it.hash }
        }) {}
        assertEquals(listOf(listOf(tx(2, 95).hash, tx(4, 85).hash)), batches)
        assertTrue(scan.complete)
        assertEquals(85L, scan.oldestBlock)
    }
}
