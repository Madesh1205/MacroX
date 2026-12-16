package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.R
import com.example.permissions.AccessibilityDisclosurePolicy
import com.example.ui.theme.BrightPurple
import com.example.ui.theme.ElectricPurple
import com.example.ui.theme.PurpleSubtle
import com.example.ui.theme.StatusInfo
import com.example.ui.theme.StatusSuccess
import com.example.ui.theme.SurfaceDivider
import com.example.ui.theme.SurfaceElevated
import com.example.ui.theme.SurfacePrimary
import com.example.ui.theme.SurfaceSecondary
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary

/**
 * Prominent in-app disclosure modal shown before launching Android Accessibility Settings.
 *
 * Complies with Google Play's Accessibility API disclosure & consent requirements:
 * - Clearly explains why MacroX requests Accessibility access, what interactions it observes,
 *   and what gestures it performs.
 * - Explicitly discloses what data is processed and confirms nothing leaves the device
 *   (`canRetrieveWindowContent="false"`, zero analytics/cloud upload).
 * - Explicitly clarifies that MacroX is a user-configured touch macro utility, not a disability
 *   accessibility tool.
 * - Explains that declining keeps the app usable with documented feature limitations and
 *   requires affirmative consent before opening Android Accessibility Settings.
 */
@Composable
fun AccessibilityDisclosureDialog(
    disclosureVersion: Int = AccessibilityDisclosurePolicy.CURRENT_DISCLOSURE_VERSION,
    alreadyConsentedVersion: Int = 0,
    onAgreeAndContinue: () -> Unit,
    onDecline: () -> Unit,
) {
    Dialog(
        onDismissRequest = onDecline,
        properties = DialogProperties(
            dismissOnBackPress = true,
            dismissOnClickOutside = false,
            usePlatformDefaultWidth = false
        )
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 24.dp)
                .testTag("a11y_disclosure_dialog"),
            shape = RoundedCornerShape(24.dp),
            color = SurfacePrimary,
            border = BorderStroke(1.dp, SurfaceDivider),
            tonalElevation = 8.dp
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .background(PurpleSubtle),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Info,
                            contentDescription = stringResource(R.string.a11y_disclosure_icon_desc),
                            tint = BrightPurple,
                            modifier = Modifier.size(24.dp)
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.a11y_disclosure_title),
                            style = MaterialTheme.typography.titleLarge,
                            color = TextPrimary,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = stringResource(
                                R.string.a11y_disclosure_version_badge,
                                disclosureVersion
                            ),
                            style = MaterialTheme.typography.labelMedium,
                            color = BrightPurple
                        )
                    }
                }

                Spacer(Modifier.height(14.dp))
                HorizontalDivider(color = SurfaceDivider)
                Spacer(Modifier.height(14.dp))

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = stringResource(R.string.a11y_disclosure_intro),
                        style = MaterialTheme.typography.bodyMedium,
                        color = TextPrimary
                    )

                    DisclosureBulletCard(
                        icon = MacroXIcons.TouchApp,
                        iconTint = BrightPurple,
                        title = stringResource(R.string.a11y_disclosure_why_title),
                        body = stringResource(R.string.a11y_disclosure_why_body)
                    )

                    DisclosureBulletCard(
                        icon = Icons.Rounded.Lock,
                        iconTint = StatusSuccess,
                        title = stringResource(R.string.a11y_disclosure_privacy_title),
                        body = stringResource(R.string.a11y_disclosure_privacy_body)
                    )

                    DisclosureBulletCard(
                        icon = Icons.Rounded.Info,
                        iconTint = StatusInfo,
                        title = stringResource(R.string.a11y_disclosure_scope_title),
                        body = stringResource(R.string.a11y_disclosure_scope_body)
                    )

                    DisclosureBulletCard(
                        icon = Icons.Rounded.Settings,
                        iconTint = TextSecondary,
                        title = stringResource(R.string.a11y_disclosure_decline_title),
                        body = stringResource(R.string.a11y_disclosure_decline_body)
                    )

                    if (alreadyConsentedVersion > 0 && alreadyConsentedVersion < disclosureVersion) {
                        Text(
                            text = stringResource(
                                R.string.a11y_disclosure_updated_notice,
                                alreadyConsentedVersion,
                                disclosureVersion
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = BrightPurple
                        )
                    } else {
                        Text(
                            text = stringResource(R.string.a11y_disclosure_footer_note),
                            style = MaterialTheme.typography.labelSmall,
                            color = TextMuted
                        )
                    }
                }

                Spacer(Modifier.height(16.dp))
                HorizontalDivider(color = SurfaceDivider)
                Spacer(Modifier.height(14.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    OutlinedButton(
                        onClick = onDecline,
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("a11y_disclosure_decline_btn"),
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, SurfaceDivider),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = TextSecondary
                        )
                    ) {
                        Text(
                            text = stringResource(R.string.a11y_disclosure_decline_action),
                            style = MaterialTheme.typography.labelLarge
                        )
                    }

                    Button(
                        onClick = onAgreeAndContinue,
                        modifier = Modifier
                            .weight(1.35f)
                            .heightIn(min = 48.dp)
                            .testTag("a11y_disclosure_accept_btn"),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = ElectricPurple,
                            contentColor = TextPrimary
                        )
                    ) {
                        Text(
                            text = stringResource(R.string.a11y_disclosure_accept_action),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DisclosureBulletCard(
    icon: ImageVector,
    iconTint: Color,
    title: String,
    body: String,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = SurfaceSecondary,
        border = BorderStroke(1.dp, SurfaceElevated)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalAlignment = Alignment.Top
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier
                    .padding(top = 2.dp)
                    .size(20.dp)
            )
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    color = TextPrimary,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = body,
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary
                )
            }
        }
    }
}
