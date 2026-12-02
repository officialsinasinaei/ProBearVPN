package com.qorvhex.qobearvpn.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.qorvhex.qobearvpn.core.ProfileRuntime
import com.qorvhex.qobearvpn.core.TunnelEngine
import com.qorvhex.qobearvpn.data.ConnectionLogStore
import com.qorvhex.qobearvpn.model.Profile
import com.qorvhex.qobearvpn.model.ProfileProvider
import com.qorvhex.qobearvpn.platform.LocalPlatformContext
import com.qorvhex.qobearvpn.platform.PlatformContext
import com.qorvhex.qobearvpn.ui.components.CustomProfileAuthDialog
import com.qorvhex.qobearvpn.ui.components.MainTab
import com.qorvhex.qobearvpn.ui.components.NothingCapsuleNavBar
import com.qorvhex.qobearvpn.ui.components.ProtonAuthDialog
import com.qorvhex.qobearvpn.ui.screens.HomeScreen
import com.qorvhex.qobearvpn.ui.screens.LogsScreen
import com.qorvhex.qobearvpn.ui.screens.OnboardingScreen
import com.qorvhex.qobearvpn.ui.screens.ServersScreen
import com.qorvhex.qobearvpn.ui.screens.SettingsScreen
import com.qorvhex.qobearvpn.ui.screens.SplitTunnelScreen
import com.qorvhex.qobearvpn.ui.theme.LocalNothingPalette
import com.qorvhex.qobearvpn.ui.theme.QobearStrings
import com.qorvhex.qobearvpn.ui.theme.QobearTheme
import kotlinx.coroutines.delay

@Composable
expect fun PlatformBackHandler(enabled: Boolean = true, onBack: () -> Unit)

@Composable
expect fun QobearApp()

@Composable
fun QobearAppContent(
    vm: QobearViewModel,
    onRequestConnect: (Profile, String) -> Unit,
    onImportOvpnClick: () -> Unit,
    onThemeDarkChanged: ((Boolean) -> Unit)? = null,
) {
    val catalog by vm.catalog.collectAsState()
    val settings by vm.settings.collectAsState()
    val splitConfig by vm.splitConfig.collectAsState()
    val connection by vm.connection.collectAsState()
    val probingIds by vm.probingIds.collectAsState()
    val probeTotal by vm.probeTotal.collectAsState()
    val banner by vm.bannerMessage.collectAsState()
    val apps by vm.installedApps.collectAsState()
    val appsLoading by vm.appsLoading.collectAsState()
    val logs by vm.logs.collectAsState()

    var currentTab by rememberSaveable { mutableStateOf(MainTab.CONNECT) }
    var showingLogs by rememberSaveable { mutableStateOf(false) }
    var customAuthProfileId by rememberSaveable { mutableStateOf<String?>(null) }
    var protonAuthProfileId by rememberSaveable { mutableStateOf<String?>(null) }
    val customAuthProfile = customAuthProfileId?.let { id -> catalog.profiles.firstOrNull { it.id == id } }
    val protonAuthProfile = protonAuthProfileId?.let { id -> catalog.profiles.firstOrNull { it.id == id } }

    LaunchedEffect(banner) {
        if (!banner.isNullOrBlank()) {
            delay(4_500)
            vm.clearBanner()
        }
    }

    CompositionLocalProvider(LocalPlatformContext provides vm.platformContext) {
        QobearTheme(
            themeMode = settings.themeMode,
            language = settings.language,
        ) {
            val palette = LocalNothingPalette.current
            val strings = remember(settings.language) { QobearStrings.of(settings.language) }

            LaunchedEffect(palette.isDark) {
                onThemeDarkChanged?.invoke(palette.isDark)
            }

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(palette.bgCanvas),
            ) {
                when {
                    catalog.storageError -> {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .statusBarsPadding()
                                .navigationBarsPadding()
                                .padding(24.dp),
                            verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.ErrorOutline,
                                contentDescription = null,
                                tint = palette.nothingRed,
                                modifier = Modifier.size(44.dp),
                            )
                            Spacer(Modifier.height(14.dp))
                            Text(
                                text = strings.storageErrorTitle,
                                color = palette.textPrimary,
                                fontSize = 19.sp,
                                fontWeight = FontWeight.Bold,
                            )
                            Spacer(Modifier.height(8.dp))
                            Text(
                                text = strings.storageErrorSub,
                                color = palette.textSecondary,
                                fontSize = 13.sp,
                            )
                            Spacer(Modifier.height(22.dp))
                            Button(
                                onClick = vm::resetStorage,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = palette.nothingRed,
                                    contentColor = palette.onAccent,
                                ),
                                shape = RoundedCornerShape(999.dp),
                            ) {
                                Text(strings.resetVaultAction)
                            }
                        }
                    }

                    else -> {
                        AnimatedContent(
                            targetState = settings.onboardingCompleted,
                            transitionSpec = {
                                (fadeIn(tween(360)) + scaleIn(initialScale = 0.96f, animationSpec = tween(360)))
                                    .togetherWith(fadeOut(tween(240)))
                            },
                            label = "rootOnboardingGate",
                        ) { onboarded ->
                            if (!onboarded) {
                                OnboardingScreen(
                                    initialRegion = settings.bypassRegion,
                                    initialDpiBypass = settings.dpiBypassEnabled,
                                    initialLanguage = settings.language,
                                    onLanguageChange = vm::setLanguage,
                                    onSaveProtonCredentials = { user, pass -> vm.saveProtonCredentials(user, pass) },
                                    onComplete = { user, pass, region, dpiBypass, lang ->
                                        vm.completeOnboarding(user, pass, region, dpiBypass, lang)
                                    },
                                )
                            } else if (showingLogs) {
                                PlatformBackHandler { showingLogs = false }
                                LogsScreen(
                                    logs = logs,
                                    strings = strings,
                                    onCopied = { vm.showBanner("COPIED") },
                                    onClear = { ConnectionLogStore.clear() },
                                    onBack = { showingLogs = false },
                                )
                            } else {
                                PlatformBackHandler(enabled = currentTab != MainTab.CONNECT) {
                                    currentTab = MainTab.CONNECT
                                }

                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .statusBarsPadding()
                                        .navigationBarsPadding(),
                                ) {
                                    AnimatedContent(
                                        targetState = currentTab,
                                        modifier = Modifier.fillMaxSize(),
                                        transitionSpec = {
                                            val forward = targetState.ordinal > initialState.ordinal
                                            (slideInHorizontally(tween(300)) { w -> if (forward) w / 4 else -w / 4 } +
                                                fadeIn(tween(260)))
                                                .togetherWith(
                                                    slideOutHorizontally(tween(260)) { w -> if (forward) -w / 5 else w / 5 } +
                                                        fadeOut(tween(180))
                                                )
                                        },
                                        label = "mainTabTransition",
                                    ) { tab ->
                                        fun promptAuthForProfile(profile: Profile) {
                                            when (profile.provider) {
                                                ProfileProvider.PROTON -> {
                                                    vm.selectProfile(profile.id)
                                                    protonAuthProfileId = profile.id
                                                }
                                                ProfileProvider.CUSTOM -> {
                                                    vm.selectProfile(profile.id)
                                                    customAuthProfileId = profile.id
                                                }
                                                ProfileProvider.TUNNELBEAR -> {
                                                    vm.selectProfile(profile.id)
                                                    currentTab = MainTab.SETTINGS
                                                }
                                            }
                                        }

                                        fun launchProfileConnection(profile: Profile, switchToHome: Boolean = false) {
                                            val accountId = vm.tunnelEngine.resolveAccountId(
                                                profile = profile,
                                                activeAccountId = catalog.activeAccountId,
                                                hasProtonCredentials = catalog.hasProtonCredentials,
                                            )
                                            when {
                                                accountId != null -> {
                                                    onRequestConnect(profile, accountId)
                                                    if (switchToHome) currentTab = MainTab.CONNECT
                                                }
                                                profile.provider == ProfileProvider.PROTON -> {
                                                    vm.selectProfile(profile.id)
                                                    protonAuthProfileId = profile.id
                                                }
                                                profile.provider == ProfileProvider.CUSTOM -> {
                                                    vm.selectProfile(profile.id)
                                                    customAuthProfileId = profile.id
                                                }
                                                else -> {
                                                    vm.selectProfile(profile.id)
                                                    vm.showBanner("ACCOUNT_REQUIRED")
                                                    currentTab = MainTab.SETTINGS
                                                }
                                            }
                                        }

                                        when (tab) {
                                            MainTab.CONNECT -> HomeScreen(
                                                catalog = catalog,
                                                settings = settings,
                                                connection = connection,
                                                probingIds = probingIds,
                                                probeTotal = probeTotal,
                                                strings = strings,
                                                onDismissError = { vm.tunnelEngine.clearError() },
                                                onDialClick = {
                                                    if (connection.active) {
                                                        vm.tunnelEngine.disconnect()
                                                    } else {
                                                        val selected = catalog.profiles.firstOrNull { it.id == catalog.selectedProfileId }
                                                            ?: catalog.profiles.firstOrNull()
                                                        if (selected == null) {
                                                            vm.showBanner("NO_PROFILES")
                                                        } else {
                                                            launchProfileConnection(selected)
                                                        }
                                                    }
                                                },
                                                onAutoBestClick = {
                                                    vm.connectAutoBest(
                                                        onNeedVpnPermission = { best, acc -> onRequestConnect(best, acc) },
                                                        onNeedCustomAuth = { customAuthProfileId = it.id },
                                                        onNeedTunnelBearAccount = { currentTab = MainTab.SETTINGS },
                                                        onNeedProtonAuth = { protonAuthProfileId = it.id },
                                                    )
                                                },
                                                onOpenServers = { currentTab = MainTab.SERVERS },
                                                onPingSelected = { p -> vm.pingSingle(p, ::promptAuthForProfile) },
                                                onOpenTelegram = {
                                                    if (!openTelegramChannel(vm.platformContext)) {
                                                        vm.showBanner("NO_INTENT_APP")
                                                    }
                                                },
                                                onOpenAccountSettings = { currentTab = MainTab.SETTINGS },
                                                onRetryCustomAuth = { failedId ->
                                                    vm.tunnelEngine.clearError()
                                                    val targetId = failedId ?: catalog.selectedProfileId
                                                    val target = catalog.profiles.firstOrNull { it.id == targetId }
                                                    if (target != null && !target.selfContained && !ProfileRuntime.isTunnelBear(target)) {
                                                        customAuthProfileId = target.id
                                                    }
                                                },
                                                onRetryProtonAuth = { failedId ->
                                                    vm.tunnelEngine.clearError()
                                                    val targetId = failedId ?: catalog.selectedProfileId
                                                    val target = catalog.profiles.firstOrNull {
                                                        it.id == targetId && it.provider == ProfileProvider.PROTON
                                                    } ?: catalog.profiles.firstOrNull { it.provider == ProfileProvider.PROTON }
                                                    if (target != null) {
                                                        protonAuthProfileId = target.id
                                                    }
                                                },
                                            )

                                            MainTab.SERVERS -> ServersScreen(
                                                catalog = catalog,
                                                connection = connection,
                                                probingIds = probingIds,
                                                probeTotal = probeTotal,
                                                strings = strings,
                                                onPingAll = { ids -> vm.pingAll(ids, ::promptAuthForProfile) },
                                                onPingSingle = { p -> vm.pingSingle(p, ::promptAuthForProfile) },
                                                onSelectAndConnect = { profile ->
                                                    launchProfileConnection(profile, switchToHome = true)
                                                },
                                                onAutoBest = {
                                                    vm.connectAutoBest(
                                                        onNeedVpnPermission = { best, acc ->
                                                            onRequestConnect(best, acc)
                                                            currentTab = MainTab.CONNECT
                                                        },
                                                        onNeedCustomAuth = { customAuthProfileId = it.id },
                                                        onNeedTunnelBearAccount = { currentTab = MainTab.SETTINGS },
                                                        onNeedProtonAuth = { protonAuthProfileId = it.id },
                                                    )
                                                },
                                                onToggleFavorite = { vm.toggleFavorite(it.id) },
                                                onDeleteCustom = { vm.removeCustomProfile(it.id) },
                                                onImportOvpn = onImportOvpnClick,
                                            )

                                            MainTab.SPLIT -> SplitTunnelScreen(
                                                config = splitConfig,
                                                connectionActive = connection.active,
                                                apps = apps,
                                                loading = appsLoading,
                                                strings = strings,
                                                onLoadApps = vm::loadInstalledAppsIfNeeded,
                                                onSave = vm::applySplitTunnelConfig,
                                            )

                                            MainTab.SETTINGS -> SettingsScreen(
                                                catalog = catalog,
                                                settings = settings,
                                                vpnActive = connection.active,
                                                strings = strings,
                                                onSaveAccount = vm::saveAccount,
                                                onSelectAccount = vm::selectAccount,
                                                onRemoveAccount = vm::removeAccount,
                                                onSaveProtonCredentials = { user, pass -> vm.saveProtonCredentials(user, pass) },
                                                onRemoveProtonCredentials = vm::removeProtonCredentials,
                                                onSelectBypassRegion = vm::setBypassRegion,
                                                onSetDns = vm::setDns,
                                                onSetLanBypass = vm::setLanBypass,
                                                onSetAutoReconnect = vm::setAutoReconnect,
                                                onSetDpiBypass = vm::setDpiBypassEnabled,
                                                onSetTheme = vm::setThemeMode,
                                                onSetLanguage = vm::setLanguage,
                                                onOpenLogs = { showingLogs = true },
                                                onReportBanner = vm::showBanner,
                                            )
                                        }
                                    }

                                    customAuthProfile?.let { target ->
                                        CustomProfileAuthDialog(
                                            profile = target,
                                            strings = strings,
                                            onDismiss = { customAuthProfileId = null },
                                            onSubmit = { user, pass, savePassword ->
                                                if (savePassword) {
                                                    vm.saveCustomProfileCredentials(target.id, user, pass) {
                                                        customAuthProfileId = null
                                                        onRequestConnect(target, TunnelEngine.CUSTOM_PROFILE_CREDENTIAL)
                                                        currentTab = MainTab.CONNECT
                                                    }
                                                } else {
                                                    customAuthProfileId = null
                                                    vm.tunnelEngine.setTransientProfileCredentials(target.id, user, pass)
                                                    onRequestConnect(target, TunnelEngine.CUSTOM_PROFILE_CREDENTIAL)
                                                    currentTab = MainTab.CONNECT
                                                }
                                            },
                                        )
                                    }

                                    protonAuthProfile?.let { target ->
                                        ProtonAuthDialog(
                                            initialUsername = catalog.protonUsername.orEmpty(),
                                            strings = strings,
                                            onDismiss = { protonAuthProfileId = null },
                                            onSubmit = { user, pass, savePassword ->
                                                if (savePassword) {
                                                    vm.saveProtonCredentials(user, pass) {
                                                        protonAuthProfileId = null
                                                        onRequestConnect(target, TunnelEngine.PROTON_CREDENTIAL)
                                                        currentTab = MainTab.CONNECT
                                                    }
                                                } else {
                                                    protonAuthProfileId = null
                                                    vm.tunnelEngine.setTransientProfileCredentials(
                                                        TunnelEngine.PROTON_CREDENTIAL,
                                                        user,
                                                        pass,
                                                    )
                                                    onRequestConnect(target, TunnelEngine.PROTON_CREDENTIAL)
                                                    currentTab = MainTab.CONNECT
                                                }
                                            },
                                        )
                                    }

                                    NothingCapsuleNavBar(
                                        selected = currentTab,
                                        strings = strings,
                                        onSelect = { currentTab = it },
                                        showSplitTab = vm.supportsAppSplitTunnel,
                                        modifier = Modifier.align(Alignment.BottomCenter),
                                    )
                                }
                            }
                        }
                    }
                }

                // Global Notification Banner across ALL screens (Onboarding, Home, Servers, Split, Settings)
                AnimatedVisibility(
                    visible = !banner.isNullOrBlank(),
                    enter = fadeIn() + slideInVertically { -it },
                    exit = fadeOut() + slideOutVertically { -it },
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .statusBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                ) {
                    val isError = banner?.let {
                        it.contains("ERROR", true) || it.contains("FAILED", true) || it == "VPN_DENIED" || it == "ACCOUNT_REQUIRED" || it == "NO_INTENT_APP"
                    } == true
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .clickable { vm.clearBanner() },
                        color = palette.surfaceElevated,
                        shape = RoundedCornerShape(16.dp),
                        border = BorderStroke(1.dp, if (isError) palette.nothingRed else palette.statusConnected),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = if (isError) Icons.Rounded.ErrorOutline else Icons.Rounded.Info,
                                contentDescription = null,
                                tint = if (isError) palette.nothingRed else palette.statusConnected,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(10.dp))
                            Text(
                                text = strings.bannerText(banner),
                                color = palette.textPrimary,
                                fontSize = 12.sp,
                                modifier = Modifier.weight(1f),
                            )
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "Dismiss",
                                tint = palette.textSecondary,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun openTelegramChannel(context: PlatformContext): Boolean {
    if (context.openExternalUrl("tg://resolve?domain=Qorvhex_Channel")) return true
    return context.openExternalUrl("https://t.me/Qorvhex_Channel")
}
