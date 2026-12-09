package io.horizontalsystems.walletkit.modules.multiswap.settings

import io.horizontalsystems.walletkit.core.ethereum.CautionViewItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal

class SwapTransactionSlippageViewModelTest {

    private val strings = SwapTransactionSlippageViewModel.ValidationStrings(
        errorZeroTitle = { "Zero Slippage" },
        errorTooLowText = { "Too low" },
        title = { "Slippage" },
        errorTooHighText = { max -> "Max $max" },
        warningUnusualText = { "Unusual slippage" },
    )

    private fun createVm(
        initialSlippage: BigDecimal = SwapTransactionSlippageViewModel.DEFAULT_SLIPPAGE,
        initialAutoEnabled: Boolean = true,
    ) = SwapTransactionSlippageViewModel(initialSlippage, initialAutoEnabled, strings, emitToUi = false)

    @Test
    fun `auto mode defaults to valid with no caution and reset disabled at default slippage`() {
        val vm = createVm()
        val state = vm.snapshotState()
        assertTrue(state.autoEnabled)
        assertTrue(state.applyEnabled)
        assertNull(state.caution)
        assertFalse(state.resetEnabled)
    }

    @Test
    fun `editing manual slippage automatically switches out of auto mode`() {
        val vm = createVm()
        vm.onSlippageChange(BigDecimal("3"))

        val state = vm.snapshotState()
        assertFalse(state.autoEnabled)
        assertEquals(BigDecimal("3"), state.slippage)
        assertTrue(state.applyEnabled)
        assertNull(state.caution)
        assertTrue(state.resetEnabled)
    }

    @Test
    fun `increment and decrement switch from auto to manual mode`() {
        val vm = createVm(initialSlippage = BigDecimal("1"), initialAutoEnabled = true)
        vm.onIncrement()

        assertFalse(vm.snapshotState().autoEnabled)
        assertEquals(BigDecimal("1.5"), vm.snapshotState().slippage)

        vm.onToggleAuto(true)
        assertTrue(vm.snapshotState().autoEnabled)

        vm.onDecrement()
        assertFalse(vm.snapshotState().autoEnabled)
        assertEquals(BigDecimal("1.0"), vm.snapshotState().slippage)
    }

    @Test
    fun `toggling auto clears manual warnings and invalid errors`() {
        val vm = createVm(initialSlippage = BigDecimal("60"), initialAutoEnabled = false)
        assertFalse(vm.snapshotState().applyEnabled)
        assertEquals(CautionViewItem.Type.Error, vm.snapshotState().caution?.type)

        vm.onToggleAuto(true)
        assertTrue(vm.snapshotState().autoEnabled)
        assertTrue(vm.snapshotState().applyEnabled)
        assertNull(vm.snapshotState().caution)

        vm.onToggleAuto(false)
        assertFalse(vm.snapshotState().autoEnabled)
        assertFalse(vm.snapshotState().applyEnabled)
        assertNotNull(vm.snapshotState().caution)
    }

    @Test
    fun `reset restores auto slippage and default slippage`() {
        val vm = createVm(initialSlippage = BigDecimal("12"), initialAutoEnabled = false)
        assertEquals(CautionViewItem.Type.Warning, vm.snapshotState().caution?.type)
        assertTrue(vm.snapshotState().resetEnabled)

        vm.onReset()
        val reset = vm.snapshotState()
        assertTrue(reset.autoEnabled)
        assertEquals(SwapTransactionSlippageViewModel.DEFAULT_SLIPPAGE, reset.slippage)
        assertNull(reset.caution)
        assertFalse(reset.resetEnabled)
    }
}
