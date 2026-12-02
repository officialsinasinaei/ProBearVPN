package com.qorvhex.qobearvpn.ui.screens

import androidx.compose.runtime.Composable

data class PlatformSettingsActions(
    val supportsVpnSystemSettings: Boolean = false,
    val openVpnSystemSettings: () -> Unit = {},
    val supportsBatteryOptimization: Boolean = false,
    val batteryOptimizationExempt: Boolean = false,
    val requestBatteryOptimization: () -> Unit = {},
)

@Composable
expect fun rememberPlatformSettingsActions(
    onReportBanner: (String) -> Unit,
): PlatformSettingsActions
