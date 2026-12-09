package io.horizontalsystems.walletkit.modules.settings.privacy

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import io.horizontalsystems.walletkit.R
import io.horizontalsystems.walletkit.core.App
import io.horizontalsystems.walletkit.core.ILocalStorage
import io.horizontalsystems.walletkit.core.ITorManager
import io.horizontalsystems.walletkit.core.ViewModelUiState
import io.horizontalsystems.walletkit.core.managers.unlistedprice.UnlistedPriceTorMode
import io.horizontalsystems.walletkit.core.managers.unlistedprice.UnlistedTokenPriceRoute
import io.horizontalsystems.walletkit.modules.nav3.HSNavigation
import io.horizontalsystems.walletkit.modules.nav3.HSPage
import io.horizontalsystems.walletkit.modules.settings.privacy.tor.TorStatus
import io.horizontalsystems.walletkit.ui.compose.ComposeAppTheme
import io.horizontalsystems.walletkit.ui.compose.components.HeaderText
import io.horizontalsystems.walletkit.ui.compose.components.HsDivider
import io.horizontalsystems.walletkit.ui.compose.components.InfoText
import io.horizontalsystems.walletkit.ui.compose.components.VSpacer
import io.horizontalsystems.walletkit.ui.compose.components.cell.SectionUniversalLawrence
import io.horizontalsystems.walletkit.uiv3.components.HSScaffold
import io.horizontalsystems.walletkit.uiv3.components.cell.CellMiddleInfo
import io.horizontalsystems.walletkit.uiv3.components.cell.CellPrimary
import io.horizontalsystems.walletkit.uiv3.components.cell.CellRightInfo
import io.horizontalsystems.walletkit.uiv3.components.cell.hs
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable

@Serializable
data object UnlistedTokenPriceSettingsPage : HSPage() {

    @Composable
    override fun GetContent(navigation: HSNavigation) {
        UnlistedTokenPriceSettingsScreen(navigation = navigation)
    }
}

@Composable
private fun UnlistedTokenPriceSettingsScreen(
    navigation: HSNavigation,
    viewModel: UnlistedTokenPriceSettingsViewModel = viewModel(
        factory = UnlistedTokenPriceSettingsViewModel.Factory()
    ),
) {
    val uiState = viewModel.uiState

    HSScaffold(
        title = stringResource(R.string.Privacy_UnlistedTokenPrices),
        onBack = navigation::removeLastOrNull,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
        ) {
            VSpacer(12.dp)
            HeaderText(text = stringResource(R.string.UnlistedPrice_Section_Route))
            SectionUniversalLawrence {
                UnlistedTokenPriceRoute.entries.forEachIndexed { index, route ->
                    if (index > 0) {
                        HsDivider()
                    }
                    SelectableOptionCell(
                        title = stringResource(route.titleRes),
                        subtitle = stringResource(route.descriptionRes),
                        selected = route == uiState.selectedRoute,
                        onClick = { viewModel.onSelectRoute(route) },
                    )
                }
            }

            VSpacer(16.dp)
            HeaderText(text = stringResource(R.string.UnlistedPrice_Section_TorTransport))
            SectionUniversalLawrence {
                UnlistedPriceTorMode.entries.forEachIndexed { index, mode ->
                    if (index > 0) {
                        HsDivider()
                    }
                    SelectableOptionCell(
                        title = stringResource(mode.titleRes),
                        subtitle = stringResource(mode.descriptionRes),
                        selected = mode == uiState.selectedTorMode,
                        onClick = { viewModel.onSelectTorMode(mode) },
                    )
                }
            }

            if (uiState.selectedRoute.usesTorFallback) {
                VSpacer(16.dp)
                val effectiveTorStatus =
                    if (uiState.selectedTorMode == UnlistedPriceTorMode.RequireFullTor && !uiState.isFullTorEnabled) {
                        TorStatus.Closed
                    } else {
                        uiState.priceTorStatus
                    }
                val (statusRes, statusColor) = when (effectiveTorStatus) {
                    TorStatus.Connected -> R.string.UnlistedPrice_TorStatus_Connected to ComposeAppTheme.colors.remus
                    TorStatus.Connecting -> R.string.UnlistedPrice_TorStatus_Connecting to ComposeAppTheme.colors.jacob
                    TorStatus.Failed -> R.string.UnlistedPrice_TorStatus_Failed to ComposeAppTheme.colors.lucian
                    TorStatus.Closed -> R.string.UnlistedPrice_TorStatus_Inactive to ComposeAppTheme.colors.grey
                }
                SectionUniversalLawrence {
                    CellPrimary(
                        middle = {
                            CellMiddleInfo(
                                title = stringResource(R.string.UnlistedPrice_TorStatus_Label).hs,
                            )
                        },
                        right = {
                            CellRightInfo(
                                titleSubheadSb = stringResource(statusRes).hs(color = statusColor),
                            )
                        },
                    )
                }
            }

            InfoText(text = stringResource(R.string.UnlistedPrice_Info_Footer))
            VSpacer(24.dp)
        }
    }
}

@Composable
private fun SelectableOptionCell(
    title: String,
    subtitle: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    CellPrimary(
        middle = {
            CellMiddleInfo(
                title = title.hs,
                subtitle = subtitle.hs,
            )
        },
        right = {
            Box(
                modifier = Modifier.size(20.dp),
                contentAlignment = Alignment.Center,
            ) {
                if (selected) {
                    Icon(
                        modifier = Modifier.size(20.dp),
                        painter = painterResource(R.drawable.ic_checkmark_20),
                        tint = ComposeAppTheme.colors.jacob,
                        contentDescription = null,
                    )
                }
            }
        },
        onClick = onClick,
    )
}

class UnlistedTokenPriceSettingsViewModel(
    private val localStorage: ILocalStorage,
    private val torManager: ITorManager,
) : ViewModelUiState<UnlistedTokenPriceSettingsUiState>() {

    private var selectedRoute: UnlistedTokenPriceRoute = localStorage.unlistedTokenPriceRouteFlow.value
    private var selectedTorMode: UnlistedPriceTorMode = localStorage.unlistedPriceTorModeFlow.value
    private var priceTorStatus: TorStatus = torManager.priceTorStatusFlow.value

    init {
        viewModelScope.launch {
            localStorage.unlistedTokenPriceRouteFlow.collect { route ->
                selectedRoute = route
                emitState()
            }
        }
        viewModelScope.launch {
            localStorage.unlistedPriceTorModeFlow.collect { mode ->
                selectedTorMode = mode
                emitState()
            }
        }
        viewModelScope.launch {
            torManager.priceTorStatusFlow.collect { status ->
                priceTorStatus = status
                emitState()
            }
        }
    }

    override fun createState() = UnlistedTokenPriceSettingsUiState(
        selectedRoute = selectedRoute,
        selectedTorMode = selectedTorMode,
        isFullTorEnabled = torManager.isTorEnabled,
        priceTorStatus = priceTorStatus,
    )

    fun onSelectRoute(route: UnlistedTokenPriceRoute) {
        localStorage.unlistedTokenPriceRoute = route
    }

    fun onSelectTorMode(mode: UnlistedPriceTorMode) {
        localStorage.unlistedPriceTorMode = mode
    }

    class Factory : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return UnlistedTokenPriceSettingsViewModel(
                localStorage = App.localStorage,
                torManager = App.torKitManager,
            ) as T
        }
    }
}

data class UnlistedTokenPriceSettingsUiState(
    val selectedRoute: UnlistedTokenPriceRoute,
    val selectedTorMode: UnlistedPriceTorMode,
    val isFullTorEnabled: Boolean,
    val priceTorStatus: TorStatus,
)
