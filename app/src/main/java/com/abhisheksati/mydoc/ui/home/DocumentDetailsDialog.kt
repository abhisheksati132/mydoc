package com.abhisheksati.mydoc.ui.home

import com.abhisheksati.mydoc.designsystem.components.AppAlertDialog
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import com.abhisheksati.mydoc.R
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.abhisheksati.mydoc.designsystem.components.OverlaySystemBars
import com.abhisheksati.mydoc.designsystem.tokens.LocalIsOled
import com.abhisheksati.mydoc.designsystem.tokens.LocalIsDark
import com.abhisheksati.mydoc.designsystem.tokens.glassRimBrush
import com.abhisheksati.mydoc.designsystem.components.AppDivider
import com.abhisheksati.mydoc.designsystem.tokens.AppSpacing
import com.abhisheksati.mydoc.designsystem.tokens.LocalAppColors
import com.abhisheksati.mydoc.designsystem.tokens.LocalAppTypography
import com.abhisheksati.mydoc.domain.model.DocumentFile
import com.abhisheksati.mydoc.domain.model.DocumentFormats
import com.abhisheksati.mydoc.ui.viewer.label
import com.abhisheksati.mydoc.util.openFile
import java.text.NumberFormat
import java.util.Locale

import androidx.compose.foundation.BorderStroke
import androidx.compose.ui.graphics.Brush
import com.abhisheksati.mydoc.designsystem.tokens.AppRadius
import com.abhisheksati.mydoc.designsystem.components.showMessage

internal fun formatByteCount(bytes: Long): String =
    NumberFormat.getNumberInstance(Locale.getDefault()).format(bytes)

@Composable
fun DocumentDetailsDialog(
    document: DocumentFile?,
    onDismiss: () -> Unit,
    onOpen: (DocumentFile) -> Unit,
    onShare: (DocumentFile) -> Unit,
    onRemove: (DocumentFile) -> Unit
) {
    if (document == null) return
    val context = LocalContext.current
    val resources = LocalResources.current
    val colors = LocalAppColors.current
    val typography = LocalAppTypography.current
    val isOled = LocalIsOled.current
    val isDark = LocalIsDark.current

    AppAlertDialog(
        onDismissRequest = onDismiss,
        shape = AppRadius.modalShape,
        containerColor = if (isOled) colors.surfaceContainerHigh else colors.surface,
        modifier = Modifier.border(
            BorderStroke(
                1.dp,
                glassRimBrush(colors, isDark)
            ),
            shape = AppRadius.modalShape
        ),
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Outlined.Info,
                    contentDescription = null,
                    tint = colors.accent,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(modifier = Modifier.width(AppSpacing.paddingSmall))
                Text(
                    text = stringResource(R.string.details_dialog_title),
                    style = typography.titleSmall,
                    color = colors.textPrimary
                )
            }
        },
        text = {
            OverlaySystemBars()
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = document.displayName,
                    style = typography.body,
                    color = colors.textPrimary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(AppSpacing.paddingMedium))
                AppDivider()
                Spacer(modifier = Modifier.height(AppSpacing.paddingSmall))

                DetailItem(
                    label = stringResource(R.string.details_format),
                    value = "${document.typeBadge} (${
                        document.extension.uppercase().ifEmpty { stringResource(R.string.details_format_na) }
                    })"
                )
                DetailItem(
                    label = stringResource(R.string.details_file_size),
                    value = "${document.formattedSize} (${formatByteCount(document.sizeBytes)} bytes)"
                )
                if (document.pageCount > 0) {
                    DetailItem(
                    label = stringResource(R.string.tool_result_pages),
                    value = pluralStringResource(R.plurals.details_pages_count, document.pageCount, document.pageCount)
                )
                }
                if (document.formattedLastOpened.isNotBlank()) {
                    DetailItem(label = stringResource(R.string.details_last_opened), value = document.formattedLastOpened)
                }
                DetailItem(
                    label = stringResource(R.string.details_mime),
                    value = document.mimeType.ifEmpty { stringResource(R.string.photo_unknown) }
                )

                val descriptor = DocumentFormats.forExtension(document.extension)
                if (descriptor != null) {
                    DetailItem(label = stringResource(R.string.details_rendering), value = descriptor.fidelity.label())
                    if (descriptor.limitations.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(AppSpacing.paddingSmall))
                        AppDivider()
                        Spacer(modifier = Modifier.height(AppSpacing.paddingSmall))
                        Text(
                            text = stringResource(R.string.details_not_shown),
                            style = typography.overline,
                            color = colors.textSecondary
                        )
                        Spacer(modifier = Modifier.height(AppSpacing.paddingXSmall))
                        descriptor.limitations.forEach { limitation ->
                            Text(
                                text = limitation,
                                style = typography.caption,
                                color = colors.textSecondary,
                                modifier = Modifier.padding(bottom = 2.dp)
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(AppSpacing.paddingSmall))
                AppDivider()
                Spacer(modifier = Modifier.height(AppSpacing.paddingMedium))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(AppSpacing.paddingSmall)
                ) {
                    DialogActionButton(
                        icon = Icons.Outlined.Share,
                        label = stringResource(R.string.menu_share),
                        onClick = {
                            onDismiss()
                            onShare(document)
                        },
                        modifier = Modifier.weight(1f)
                    )
                    DialogActionButton(
                        icon = Icons.AutoMirrored.Outlined.OpenInNew,
                        label = stringResource(R.string.details_open_with),
                        onClick = {
                            onDismiss()
                            val mime = document.mimeType.ifEmpty { "application/pdf" }
                            val launchScope = (context as? androidx.lifecycle.LifecycleOwner)?.lifecycleScope
                                ?: kotlinx.coroutines.CoroutineScope(
                                    kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate
                                )
                            launchScope.launch {
                                if (!openFile(context, Uri.parse(document.uri), mime)) {
                                    context.showMessage(resources.getString(R.string.details_no_app))
                                }
                            }
                        },
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        },
        confirmButton = {
            Box(
                modifier = Modifier
                    .heightIn(min = AppSpacing.minTouchTarget)
                    .clip(AppRadius.roundShape)
                    .background(colors.accent)
                    .clickable {
                        onDismiss()
                        onOpen(document)
                    }
                    .padding(horizontal = AppSpacing.paddingLarge),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = stringResource(R.string.action_open),
                    style = typography.label,
                    color = colors.background
                )
            }
        },
        dismissButton = {
            Box(
                modifier = Modifier
                    .heightIn(min = AppSpacing.minTouchTarget)
                    .clip(AppRadius.roundShape)
                    .border(
                        width = AppSpacing.dividerThickness,
                        color = colors.error,
                        shape = AppRadius.roundShape
                    )
                    .clickable {
                        onDismiss()
                        onRemove(document)
                    }
                    .padding(horizontal = AppSpacing.paddingMedium),
                contentAlignment = Alignment.Center
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Outlined.DeleteOutline,
                        contentDescription = null,
                        tint = colors.error,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = stringResource(R.string.action_remove),
                        style = typography.label,
                        color = colors.error
                    )
                }
            }
        }
    )
}

@Composable
private fun DetailItem(label: String, value: String) {
    val colors = LocalAppColors.current
    val typography = LocalAppTypography.current

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = label,
            style = typography.caption,
            color = colors.textSecondary
        )
        Text(
            text = value,
            style = typography.caption,
            color = colors.textPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun DialogActionButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = LocalAppColors.current
    val typography = LocalAppTypography.current

    Box(
        modifier = modifier
            .heightIn(min = AppSpacing.minTouchTarget)
            .clip(AppRadius.roundShape)
            .border(
                width = AppSpacing.dividerThickness,
                color = colors.divider,
                shape = AppRadius.roundShape
            )
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = colors.textPrimary,
                modifier = Modifier.size(16.dp)
            )
            Spacer(modifier = Modifier.width(AppSpacing.paddingSmall))
            Text(
                text = label,
                style = typography.label,
                color = colors.textPrimary
            )
        }
    }
}
