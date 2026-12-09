package io.horizontalsystems.walletkit.modules.multiswap.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import io.horizontalsystems.walletkit.R
import io.horizontalsystems.walletkit.core.ethereum.CautionViewItem
import io.horizontalsystems.walletkit.modules.evmfee.ButtonsGroupWithShade
import io.horizontalsystems.walletkit.modules.evmfee.Cautions
import io.horizontalsystems.walletkit.modules.evmfee.NumberInputWithButtons
import io.horizontalsystems.walletkit.modules.nav3.HSNavigation
import io.horizontalsystems.walletkit.modules.nav3.HSPage
import io.horizontalsystems.walletkit.modules.nav3.LocalResultEventBus
import io.horizontalsystems.walletkit.serializers.BigDecimalSerializer
import io.horizontalsystems.walletkit.ui.compose.ComposeAppTheme
import io.horizontalsystems.walletkit.ui.compose.TranslatableString
import io.horizontalsystems.walletkit.ui.compose.components.MenuItem
import io.horizontalsystems.walletkit.ui.compose.components.VSpacer
import io.horizontalsystems.walletkit.uiv3.components.HSScaffold
import io.horizontalsystems.walletkit.uiv3.components.cell.CellMiddleInfo
import io.horizontalsystems.walletkit.uiv3.components.cell.CellRightControlsSwitcher
import io.horizontalsystems.walletkit.uiv3.components.cell.hs
import io.horizontalsystems.walletkit.uiv3.components.controls.HSButton
import io.horizontalsystems.walletkit.uiv3.components.info.TextBlock
import io.horizontalsystems.walletkit.uiv3.components.section.SectionHeader
import kotlinx.serialization.Serializable
import java.math.BigDecimal

@Serializable
data class SwapSettingsSlippagePage(val input: Input) : HSPage() {
    @Composable
    override fun GetContent(navigation: HSNavigation) {
        SwapSlippageSettingsScreen(navigation, input.slippage, input.autoEnabled)
    }

    @Serializable
    data class Input(
        @Serializable(with = BigDecimalSerializer::class) val slippage: BigDecimal,
        val autoEnabled: Boolean = true,
    )

    data class Result(
        val slippage: BigDecimal,
        val autoEnabled: Boolean = false,
    )
}

@Composable
fun SwapSlippageSettingsScreen(
    navigation: HSNavigation,
    initialSlippage: BigDecimal,
    initialAutoEnabled: Boolean = true,
) {
    val resultEventBus = LocalResultEventBus.current
    val viewModel = viewModel<SwapTransactionSlippageViewModel>(
        initializer = SwapTransactionSlippageViewModel.init(initialSlippage, initialAutoEnabled)
    )
    val uiState = viewModel.uiState

    HSScaffold(
        title = stringResource(R.string.SendEvmSettings_SlippageTolerance),
        onBack = navigation::removeLastOrNull,
        menuItems = listOf(
            MenuItem(
                title = TranslatableString.ResString(R.string.Button_Reset),
                enabled = uiState.resetEnabled,
                onClick = {
                    viewModel.onReset()
                },
                tint = ComposeAppTheme.colors.jacob
            )
        ),
        bottomBar = {
            ButtonsGroupWithShade {
                HSButton(
                    modifier = Modifier
                        .padding(horizontal = 16.dp)
                        .fillMaxWidth(),
                    title = stringResource(id = R.string.Button_Apply),
                    enabled = uiState.applyEnabled,
                    onClick = {
                        resultEventBus.sendResult(
                            SwapSettingsSlippagePage.Result(
                                slippage = uiState.slippage,
                                autoEnabled = uiState.autoEnabled,
                            )
                        )
                        navigation.removeLastOrNull()
                    }
                )
            }
        }
    ) {
        Column(
            modifier = Modifier
                .verticalScroll(rememberScrollState())
                .fillMaxSize()
        ) {
            VSpacer(12.dp)
            Row(
                modifier = Modifier
                    .padding(horizontal = 16.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(ComposeAppTheme.colors.lawrence)
                    .border(0.5.dp, ComposeAppTheme.colors.blade, RoundedCornerShape(16.dp))
                    .padding(16.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(modifier = Modifier.weight(1f)) {
                    CellMiddleInfo(title = stringResource(R.string.SwapSettings_AutoSlippage_Title).hs)
                }
                Box(
                    modifier = Modifier.widthIn(max = 200.dp),
                    contentAlignment = Alignment.CenterEnd
                ) {
                    CellRightControlsSwitcher(
                        checked = uiState.autoEnabled,
                        onCheckedChange = { enabled ->
                            viewModel.onToggleAuto(enabled)
                        }
                    )
                }
            }
            TextBlock(
                text = stringResource(R.string.SwapSettings_AutoSlippage_Description),
            )
            VSpacer(16.dp)

            SectionHeader(
                modifier = Modifier.padding(horizontal = 16.dp),
                title = stringResource(R.string.SwapSettings_ManualSlippage_Header),
            )
            VSpacer(8.dp)

            val textColor = when {
                uiState.autoEnabled -> ComposeAppTheme.colors.grey
                uiState.caution?.type == CautionViewItem.Type.Error -> ComposeAppTheme.colors.lucian
                uiState.caution?.type == CautionViewItem.Type.Warning -> ComposeAppTheme.colors.jacob
                else -> ComposeAppTheme.colors.leah
            }

            NumberInputWithButtons(
                value = uiState.slippage,
                decimals = SwapTransactionSlippageViewModel.DECIMALS,
                textColor = textColor,
                onValueChange = { newValue ->
                    viewModel.onSlippageChange(newValue)
                },
                onClickIncrement = {
                    viewModel.onIncrement()
                },
                onClickDecrement = {
                    viewModel.onDecrement()
                }
            )
            TextBlock(
                text = stringResource(R.string.SendEvmSettings_SlippageTolerance_Info),
            )

            uiState.caution?.let {
                Cautions(listOf(it))
            }

            VSpacer(32.dp)
        }
    }
}
