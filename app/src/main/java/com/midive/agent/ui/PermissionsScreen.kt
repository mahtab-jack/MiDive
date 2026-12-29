package com.midive.agent.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.midive.agent.R
import com.midive.agent.ui.theme.LocalMiDivePalette
import com.midive.agent.util.PermissionStatus

@Composable
fun PermissionsScreen(
    permissions: PermissionStatus,
    onBack: () -> Unit,
    onRequestMic: () -> Unit,
    onOpenAccessibility: () -> Unit,
    onOpenOverlay: () -> Unit,
    onRequestNotifications: () -> Unit,
    onOpenBattery: () -> Unit,
    onOpenNotificationAccess: () -> Unit,
    onOpenWriteSettings: () -> Unit
) {
    val palette = LocalMiDivePalette.current

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.canvas)
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 24.dp)
            .verticalScroll(rememberScrollState())
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(64.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(palette.surface)
                    .border(1.dp, palette.border, RoundedCornerShape(10.dp))
                    .clickable(onClick = onBack),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_arrow_back),
                    contentDescription = "Back",
                    tint = palette.ink,
                    modifier = Modifier.size(20.dp)
                )
            }
            Text(
                text = "Permissions",
                style = MaterialTheme.typography.titleLarge,
                color = palette.ink,
                modifier = Modifier.weight(1f)
            )
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(
                        if (permissions.allGranted) palette.accentGreenBg else palette.accentAmberBg
                    )
                    .padding(horizontal = 12.dp, vertical = 5.dp)
            ) {
                Text(
                    text = "${permissions.grantedCount}/${permissions.totalCount}",
                    style = MaterialTheme.typography.labelMedium.copy(
                        fontFeatureSettings = "tnum"
                    ),
                    color = if (permissions.allGranted) palette.accentGreenFg else palette.accentAmberFg
                )
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(palette.surface)
                .border(1.dp, palette.border, RoundedCornerShape(12.dp))
        ) {
            PermissionRow(
                iconRes = R.drawable.ic_mic,
                label = "Microphone",
                granted = permissions.microphone,
                onClick = onRequestMic
            )
            HorizontalDivider(color = palette.border)
            PermissionRow(
                iconRes = R.drawable.ic_accessibility,
                label = "Accessibility",
                granted = permissions.accessibility,
                onClick = onOpenAccessibility
            )
            HorizontalDivider(color = palette.border)
            PermissionRow(
                iconRes = R.drawable.ic_layers,
                label = "Overlay",
                granted = permissions.overlay,
                onClick = onOpenOverlay
            )
            HorizontalDivider(color = palette.border)
            PermissionRow(
                iconRes = R.drawable.ic_notifications,
                label = "Notifications",
                granted = permissions.notifications,
                onClick = onRequestNotifications
            )
            HorizontalDivider(color = palette.border)
            PermissionRow(
                iconRes = R.drawable.ic_battery_charging,
                label = "Battery",
                granted = permissions.batteryUnrestricted,
                onClick = onOpenBattery
            )
        }

        Spacer(modifier = Modifier.height(22.dp))

        Text(
            text = "Optional",
            style = MaterialTheme.typography.labelMedium,
            color = palette.muted,
            modifier = Modifier.padding(bottom = 8.dp)
        )

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(palette.surface)
                .border(1.dp, palette.border, RoundedCornerShape(12.dp))
        ) {
            PermissionRow(
                iconRes = R.drawable.ic_notifications,
                label = "Notification access",
                granted = permissions.notificationListener,
                onClick = onOpenNotificationAccess
            )
            HorizontalDivider(color = palette.border)
            PermissionRow(
                iconRes = R.drawable.ic_tune,
                label = "Brightness control",
                granted = permissions.writeSettings,
                onClick = onOpenWriteSettings
            )
        }

        Spacer(modifier = Modifier.height(24.dp))
    }
}

@Composable
private fun PermissionRow(
    @DrawableRes iconRes: Int,
    label: String,
    granted: Boolean,
    onClick: () -> Unit
) {
    val palette = LocalMiDivePalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(if (granted) palette.accentGreenBg else palette.canvas),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                tint = if (granted) palette.accentGreenFg else palette.ink,
                modifier = Modifier.size(20.dp)
            )
        }

        Spacer(modifier = Modifier.width(14.dp))

        Text(
            text = label,
            style = MaterialTheme.typography.titleMedium,
            color = palette.ink,
            modifier = Modifier.weight(1f)
        )

        if (granted) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(palette.accentGreenBg)
                    .padding(horizontal = 10.dp, vertical = 4.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_check),
                        contentDescription = null,
                        tint = palette.accentGreenFg,
                        modifier = Modifier.size(14.dp)
                    )
                    Text(
                        text = "On",
                        style = MaterialTheme.typography.labelMedium,
                        color = palette.accentGreenFg
                    )
                }
            }
        } else {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = "Off",
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.muted
                )
                Icon(
                    painter = painterResource(R.drawable.ic_chevron_right),
                    contentDescription = null,
                    tint = palette.muted,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}
