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
import io.horizontalsystems.walletkit.modules.approvals.ApprovalScanTorMode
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
data object ApprovalScanPrivacyPage : HSPage() {

    @Composable
    override fun GetContent(navigation: HSNavigation) {
        ApprovalScanPrivacyScreen(navigation = navigation)
    }
}

@Composable
private fun ApprovalScanPrivacyScreen(
    navigation: HSNavigation,
    viewModel: ApprovalScanPrivacyViewModel = viewModel(
        factory = ApprovalScanPrivacyViewModel.Factory()
    ),
) {
    val uiState = viewModel.uiState

    HSScaffold(
        title = stringResource(R.string.Privacy_ApprovalScan),
        onBack = navigation::removeLastOrNull,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
        ) {
            VSpacer(12.dp)
            HeaderText(text = stringResource(R.string.ApprovalAccess_Section_TorTransport))
            SectionUniversalLawrence {
                ApprovalScanTorMode.entries.forEachIndexed { index, mode ->
                    if (index > 0) {
                        HsDivider()
                    }
                    CellPrimary(
                        middle = {
                            CellMiddleInfo(
                                title = stringResource(mode.titleRes).hs,
                                subtitle = stringResource(mode.descriptionRes).hs,
                            )
                        },
                        right = {
                            Box(
                                modifier = Modifier.size(20.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (mode == uiState.selectedMode) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_checkmark_20),
                                        tint = ComposeAppTheme.colors.jacob,
                                        contentDescription = null,
                                    )
                                }
                            }
                        },
                        onClick = { viewModel.onSelectMode(mode) },
                    )
                }
            }

            VSpacer(16.dp)
            val effectiveTorStatus =
                if (uiState.selectedMode == ApprovalScanTorMode.FollowWalletTor && !uiState.isFullTorEnabled) {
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
                            title = stringResource(R.string.ApprovalAccess_TorStatus_Label).hs,
                        )
                    },
                    right = {
                        CellRightInfo(
                            title = stringResource(statusRes).hs(color = statusColor),
                        )
                    },
                )
            }

            VSpacer(8.dp)
            InfoText(
                text = stringResource(R.string.ApprovalAccess_TorPrivacyNote),
                paddingBottom = 32.dp,
            )
        }
    }
}

class ApprovalScanPrivacyViewModel(
    private val localStorage: ILocalStorage,
    private val torManager: ITorManager,
) : ViewModelUiState<ApprovalScanPrivacyUiState>() {

    private var selectedMode = localStorage.approvalScanTorModeFlow.value
    private var isFullTorEnabled = torManager.isTorEnabled
    private var priceTorStatus = torManager.priceTorStatusFlow.value

    init {
        viewModelScope.launch {
            localStorage.approvalScanTorModeFlow.collect {
                selectedMode = it
                emitState()
            }
        }
        viewModelScope.launch {
            torManager.priceTorStatusFlow.collect {
                priceTorStatus = it
                isFullTorEnabled = torManager.isTorEnabled
                emitState()
            }
        }
    }

    override fun createState() = ApprovalScanPrivacyUiState(
        selectedMode = selectedMode,
        isFullTorEnabled = isFullTorEnabled,
        priceTorStatus = priceTorStatus,
    )

    fun onSelectMode(mode: ApprovalScanTorMode) {
        if (localStorage.approvalScanTorMode == mode) return
        localStorage.approvalScanTorMode = mode
        if (mode == ApprovalScanTorMode.FollowWalletTor && !torManager.isTorEnabled) {
            val pricesNeedAuxTor = localStorage.unlistedTokenPriceRoute.usesTorFallback &&
                localStorage.unlistedPriceTorMode == UnlistedPriceTorMode.OnDemand
            if (!pricesNeedAuxTor) {
                torManager.stopAuxiliaryTor()
            }
        }
    }

    class Factory : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return ApprovalScanPrivacyViewModel(App.localStorage, App.torKitManager) as T
        }
    }
}

data class ApprovalScanPrivacyUiState(
    val selectedMode: ApprovalScanTorMode,
    val isFullTorEnabled: Boolean,
    val priceTorStatus: TorStatus,
)
