package io.horizontalsystems.walletkit.core.managers

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.math.BigDecimal

class NgnRateManagerTest {

    @Before
    fun setUp() {
        NgnRateManager.resetForTest()
    }

    @After
    fun tearDown() {
        NgnRateManager.resetForTest()
    }

    @Test
    fun `handles NGN case-insensitively and maps source currency to USD`() {
        assertTrue(NgnRateManager.handles("NGN"))
        assertTrue(NgnRateManager.handles("ngn"))
        assertFalse(NgnRateManager.handles("USD"))
        assertFalse(NgnRateManager.handles("EUR"))

        assertEquals("USD", NgnRateManager.sourceCurrency("NGN"))
        assertEquals("USD", NgnRateManager.sourceCurrency("ngn"))
        assertEquals("EUR", NgnRateManager.sourceCurrency("EUR"))
    }

    @Test
    fun `parses open er-api multi-currency response and filters invalid values`() {
        val valid = """{"result":"success","base_code":"USD","rates":{"USD":1,"NGN":1374.60111,"EUR":0.92,"GBP":0.79,"BAD":-5,"ZERO":0}}"""
        val parsed = NgnRateManager.parseOpenErApiRates(valid)
        assertEquals(BigDecimal("1374.60111"), parsed?.get("NGN"))
        assertEquals(BigDecimal("0.92"), parsed?.get("EUR"))
        assertEquals(BigDecimal("0.79"), parsed?.get("GBP"))
        assertNull(parsed?.get("BAD"))
        assertNull(parsed?.get("ZERO"))

        assertNull(NgnRateManager.parseOpenErApiRates("""{"result":"error","rates":{"NGN":1374.6}}"""))
    }

    @Test
    fun `parses fawaz currency-api fallback response for NGN and other fiat currencies`() {
        val valid = """{"date":"2026-12-10","usd":{"ngn":1371.03296883,"eur":0.92,"gbp":0.79,"cad":1.41,"btc":0.00001}}"""
        val parsed = NgnRateManager.parseFawazCurrencyApiRates(valid)
        assertEquals(BigDecimal("1371.03296883"), parsed?.get("NGN"))
        assertEquals(BigDecimal("0.92"), parsed?.get("EUR"))
        assertEquals(BigDecimal("0.79"), parsed?.get("GBP"))
        assertEquals(BigDecimal("1.41"), parsed?.get("CAD"))

        assertNull(NgnRateManager.parseFawazCurrencyApiRates("""{"usd":{"ngn":0}}"""))
    }

    @Test
    fun `ensureFresh populates NGN and all other fiat currencies reactively`() = runBlocking {
        assertNull(NgnRateManager.currentRate)
        assertNull(NgnRateManager.rateFor("EUR"))
        assertEquals(BigDecimal.ONE, NgnRateManager.rateFor("USD"))

        NgnRateManager.customRatesFetcher = {
            mapOf(
                "NGN" to BigDecimal("1400.50"),
                "EUR" to BigDecimal("0.92"),
                "GBP" to BigDecimal("0.79"),
            )
        }
        NgnRateManager.ensureFresh(force = true)

        val ngn = withTimeout(3_000) { NgnRateManager.rateFlow.first { it != null } }
        val eur = withTimeout(3_000) { NgnRateManager.rateFlowFor("EUR").first { it != null } }
        val gbp = withTimeout(3_000) { NgnRateManager.rateFlowFor("gbp").first { it != null } }

        assertEquals(BigDecimal("1400.50"), ngn)
        assertEquals(BigDecimal("1400.50"), NgnRateManager.currentRate)
        assertEquals(BigDecimal("0.92"), eur)
        assertEquals(BigDecimal("0.79"), gbp)
    }

    @Test
    fun `expired cached rates return null and clear flows`() {
        val twoDaysAgo = System.currentTimeMillis() - (48L * 60L * 60L * 1000L)
        NgnRateManager.setRatesForTest(
            mapOf("NGN" to BigDecimal("1375.00"), "EUR" to BigDecimal("0.92")),
            timestamp = twoDaysAgo,
        )

        assertNull(NgnRateManager.currentRate)
        assertNull(NgnRateManager.rateFor("EUR"))
        assertNull(NgnRateManager.rateFlow.value)
        assertTrue(NgnRateManager.ratesFlow.value.isEmpty())
    }
}
