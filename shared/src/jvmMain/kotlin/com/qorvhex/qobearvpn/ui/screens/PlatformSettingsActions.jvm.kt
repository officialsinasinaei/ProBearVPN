package com.qorvhex.qobearvpn.ui.screens

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember

@Composable
actual fun rememberPlatformSettingsActions(
    onReportBanner: (String) -> Unit,
): PlatformSettingsActions = remember { PlatformSettingsActions() }
