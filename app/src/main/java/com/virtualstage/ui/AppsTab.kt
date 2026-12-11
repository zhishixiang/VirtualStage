package com.virtualstage.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Clear
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.virtualstage.R
import com.virtualstage.model.AppStagePolicy
import com.virtualstage.model.StageConfig
import com.virtualstage.ui.theme.LocalStatusPalette

private enum class AppFilterMode {
    ALL,
    SELECTED
}

@Composable
fun AppsTab(
    isWide: Boolean,
    isShortHeight: Boolean = false,
    installedApps: List<AppEntry>,
    isLoadingApps: Boolean,
    whitelist: Set<String>,
    stagedPackages: Set<String>,
    perAppPolicies: Map<String, AppStagePolicy>,
    globalConfig: StageConfig,
    onTogglePackage: (String, Boolean) -> Unit,
    onUpdateAppPolicy: (String, AppStagePolicy?, Boolean?) -> Unit,
    onClearWhitelist: () -> Unit
) {
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var filterMode by rememberSaveable { mutableStateOf(AppFilterMode.ALL) }
    var showSystemApps by rememberSaveable { mutableStateOf(false) }
    var showClearDialog by remember { mutableStateOf(false) }
    var policyTargetApp by remember { mutableStateOf<AppEntry?>(null) }

    val baseApps = remember(installedApps, showSystemApps, whitelist) {
        installedApps.filter { app ->
            showSystemApps || (!app.isSystem && app.hasLauncher) || app.packageName in whitelist
        }
    }

    val filtered = remember(baseApps, searchQuery, filterMode, whitelist) {
        baseApps.asSequence()
            .filter { app ->
                when (filterMode) {
                    AppFilterMode.ALL -> true
                    AppFilterMode.SELECTED -> app.packageName in whitelist
                }
            }
            .filter { app ->
                searchQuery.isBlank() ||
                    app.label.contains(searchQuery, ignoreCase = true) ||
                    app.packageName.contains(searchQuery, ignoreCase = true)
            }
            .sortedWith(
                compareByDescending<AppEntry> { it.packageName in whitelist }
                    .thenByDescending { perAppPolicies[it.packageName]?.isDefault() == false }
                    .thenBy { it.label.lowercase() }
            )
            .toList()
    }

    val summaryLabels = PolicySummaryLabels(
        muteOn = stringResource(R.string.policy_summary_mute_on),
        muteOff = stringResource(R.string.policy_summary_mute_off),
        autoStageOn = stringResource(R.string.policy_summary_autostage_on),
        autoStageOff = stringResource(R.string.policy_summary_autostage_off),
        matchMain = stringResource(R.string.policy_summary_match_main)
    )

    if (showClearDialog) {
        AlertDialog(
            onDismissRequest = { showClearDialog = false },
            title = { Text(stringResource(R.string.apps_clear_confirm_title)) },
            text = { Text(stringResource(R.string.apps_clear_confirm_desc, whitelist.size)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showClearDialog = false
                        onClearWhitelist()
                    }
                ) {
                    Text(stringResource(R.string.dialog_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearDialog = false }) {
                    Text(stringResource(R.string.dialog_cancel))
                }
            }
        )
    }

    LazyVerticalGrid(
        columns = GridCells.Fixed(if (isWide) 2 else 1),
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = if (isWide) 20.dp else 16.dp),
        contentPadding = PaddingValues(top = if (isShortHeight) 4.dp else 8.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item(key = "apps_header", span = { GridItemSpan(maxLineSpan) }) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(if (isShortHeight) 4.dp else 6.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.apps_title_count, whitelist.size),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    if (whitelist.isNotEmpty()) {
                        TextButton(onClick = { showClearDialog = true }) {
                            Icon(Icons.Rounded.DeleteSweep, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.size(4.dp))
                            Text(stringResource(R.string.apps_action_clear_all))
                        }
                    }
                }
                Text(
                    text = stringResource(R.string.apps_subtitle_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = if (isShortHeight) 1 else Int.MAX_VALUE,
                    overflow = TextOverflow.Ellipsis
                )

                val chipScrollState = rememberScrollState()
                if (isShortHeight) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        OutlinedTextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            placeholder = { Text(stringResource(R.string.apps_search_hint), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                            trailingIcon = {
                                if (searchQuery.isNotEmpty()) {
                                    IconButton(onClick = { searchQuery = "" }) {
                                        Icon(
                                            imageVector = Icons.Rounded.Clear,
                                            contentDescription = stringResource(R.string.apps_clear_search)
                                        )
                                    }
                                }
                            },
                            singleLine = true,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.weight(1f)
                        )
                        Row(
                            modifier = Modifier.horizontalScroll(chipScrollState),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            FilterChip(
                                selected = filterMode == AppFilterMode.ALL,
                                onClick = { filterMode = AppFilterMode.ALL },
                                label = { Text(stringResource(R.string.apps_filter_all, baseApps.size)) }
                            )
                            FilterChip(
                                selected = filterMode == AppFilterMode.SELECTED,
                                onClick = { filterMode = AppFilterMode.SELECTED },
                                label = { Text(stringResource(R.string.apps_filter_selected, whitelist.size)) }
                            )
                            FilterChip(
                                selected = showSystemApps,
                                onClick = { showSystemApps = !showSystemApps },
                                leadingIcon = if (showSystemApps) {
                                    { Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
                                } else null,
                                label = { Text(stringResource(R.string.apps_filter_system)) }
                            )
                        }
                    }
                } else {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        placeholder = { Text(stringResource(R.string.apps_search_hint)) },
                        leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                        trailingIcon = {
                            if (searchQuery.isNotEmpty()) {
                                IconButton(onClick = { searchQuery = "" }) {
                                    Icon(
                                        imageVector = Icons.Rounded.Clear,
                                        contentDescription = stringResource(R.string.apps_clear_search)
                                    )
                                }
                            }
                        },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(chipScrollState),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        FilterChip(
                            selected = filterMode == AppFilterMode.ALL,
                            onClick = { filterMode = AppFilterMode.ALL },
                            label = { Text(stringResource(R.string.apps_filter_all, baseApps.size)) }
                        )
                        FilterChip(
                            selected = filterMode == AppFilterMode.SELECTED,
                            onClick = { filterMode = AppFilterMode.SELECTED },
                            label = { Text(stringResource(R.string.apps_filter_selected, whitelist.size)) }
                        )
                        FilterChip(
                            selected = showSystemApps,
                            onClick = { showSystemApps = !showSystemApps },
                            leadingIcon = if (showSystemApps) {
                                { Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
                            } else null,
                            label = { Text(stringResource(R.string.apps_filter_system)) }
                        )
                    }
                }
            }
        }

        when {
            isLoadingApps && installedApps.isEmpty() -> {
                item(key = "apps_state", span = { GridItemSpan(maxLineSpan) }) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 180.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            CircularProgressIndicator()
                            Text(
                                text = stringResource(R.string.apps_loading),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
            filtered.isEmpty() -> {
                item(key = "apps_state", span = { GridItemSpan(maxLineSpan) }) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 180.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = stringResource(R.string.apps_empty_match),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
            else -> {
                items(filtered, key = { it.packageName }) { app ->
                    val checked = app.packageName in whitelist
                    val isStagedNow = app.packageName in stagedPackages
                    val policy = perAppPolicies[app.packageName]
                    val hasCustomPolicy = policy?.isDefault() == false
                    val policySummary = AppPolicySummaryFormatter.format(policy, globalConfig, summaryLabels)
                    WhitelistAppRow(
                        app = app,
                        checked = checked,
                        isStagedNow = isStagedNow,
                        hasCustomPolicy = hasCustomPolicy,
                        policySummary = policySummary,
                        onToggle = { onTogglePackage(app.packageName, !checked) },
                        onEditPolicy = { policyTargetApp = app }
                    )
                }
            }
        }
    }

    policyTargetApp?.let { target ->
        AppPolicyDialog(
            app = target,
            initialPolicy = perAppPolicies[target.packageName] ?: AppStagePolicy(),
            globalConfig = globalConfig,
            isAutoStageEnabled = target.packageName in whitelist,
            onDismiss = { policyTargetApp = null },
            onSave = { updated, enableAutoStage ->
                onUpdateAppPolicy(target.packageName, updated, enableAutoStage)
                policyTargetApp = null
            }
        )
    }
}

@Composable
private fun WhitelistAppRow(
    app: AppEntry,
    checked: Boolean,
    isStagedNow: Boolean,
    hasCustomPolicy: Boolean,
    policySummary: String,
    onToggle: () -> Unit,
    onEditPolicy: () -> Unit
) {
    val statusPalette = LocalStatusPalette.current
    val shape = RoundedCornerShape(14.dp)
    Surface(
        shape = shape,
        color = if (checked) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
        } else {
            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)
        },
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Min),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clickable(onClick = onEditPolicy)
                    .padding(start = 12.dp, top = 10.dp, bottom = 10.dp, end = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                AppIconThumb(packageName = app.packageName, contentDescription = app.label, size = 40.dp)
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = app.label,
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = if (checked) FontWeight.SemiBold else FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        if (isStagedNow) {
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = statusPalette.okContainer
                            ) {
                                Text(
                                    text = stringResource(R.string.badge_staged_now),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = statusPalette.onOkContainer,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                                )
                            }
                        }
                        if (hasCustomPolicy) {
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = MaterialTheme.colorScheme.secondaryContainer
                            ) {
                                Text(
                                    text = stringResource(R.string.badge_custom_policy),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                                )
                            }
                        }
                    }
                    Text(
                        text = app.packageName,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (policySummary.isNotEmpty()) {
                        Text(
                            text = policySummary,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                    contentDescription = stringResource(R.string.action_app_policy),
                    tint = if (hasCustomPolicy) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.size(22.dp)
                )
            }
            VerticalDivider(
                modifier = Modifier.height(28.dp),
                thickness = 1.dp,
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f)
            )
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .clickable(onClick = onToggle)
                    .padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center
            ) {
                Switch(
                    checked = checked,
                    onCheckedChange = { onToggle() }
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AppPolicyDialog(
    app: AppEntry,
    initialPolicy: AppStagePolicy,
    globalConfig: StageConfig,
    isAutoStageEnabled: Boolean,
    onDismiss: () -> Unit,
    onSave: (AppStagePolicy?, Boolean?) -> Unit
) {
    var muteOverride by remember(app.packageName) { mutableStateOf(initialPolicy.muteOverride) }
    var autoStageOverride by remember(app.packageName) { mutableStateOf(initialPolicy.autoStageOnLeaveOverride) }
    var enableAutoStageOnSave by remember(app.packageName) { mutableStateOf(true) }
    var matchMainOverride by remember(app.packageName) { mutableStateOf(initialPolicy.matchMainDisplayOverride) }
    var fpsOverride by remember(app.packageName) { mutableStateOf(initialPolicy.fpsLimitOverride) }
    var widthText by remember(app.packageName) {
        mutableStateOf((initialPolicy.virtualWidth ?: globalConfig.virtualWidth).toString())
    }
    var heightText by remember(app.packageName) {
        mutableStateOf((initialPolicy.virtualHeight ?: globalConfig.virtualHeight).toString())
    }
    var dpiText by remember(app.packageName) {
        mutableStateOf((initialPolicy.virtualDpi ?: globalConfig.virtualDpi).toString())
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(stringResource(R.string.policy_dialog_title))
                Text(
                    text = app.label,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                PolicyTriStateRow(
                    title = stringResource(R.string.policy_mute_label),
                    value = muteOverride,
                    onChange = { muteOverride = it }
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = stringResource(R.string.fps_limit_title),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        FilterChip(
                            selected = fpsOverride == null,
                            onClick = { fpsOverride = null },
                            label = { Text(stringResource(R.string.policy_follow_global)) }
                        )
                        FPS_LIMIT_OPTIONS.forEach { fps ->
                            FilterChip(
                                selected = fpsOverride == fps,
                                onClick = { fpsOverride = fps },
                                label = {
                                    Text(
                                        if (fps == 0) stringResource(R.string.fps_limit_off)
                                        else stringResource(R.string.fps_limit_value, fps)
                                    )
                                }
                            )
                        }
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                PolicyTriStateRow(
                    title = stringResource(R.string.policy_autostage_label),
                    value = autoStageOverride,
                    onChange = { autoStageOverride = it }
                )
                if (!isAutoStageEnabled && autoStageOverride == true) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.policy_autostage_requires_switch_hint),
                                style = MaterialTheme.typography.bodySmall
                            )
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { enableAutoStageOnSave = !enableAutoStageOnSave },
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Checkbox(
                                    checked = enableAutoStageOnSave,
                                    onCheckedChange = { enableAutoStageOnSave = it }
                                )
                                Text(
                                    text = stringResource(R.string.policy_enable_autostage_on_save),
                                    style = MaterialTheme.typography.labelLarge
                                )
                            }
                        }
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = stringResource(R.string.policy_display_label),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        FilterChip(
                            selected = matchMainOverride == null,
                            onClick = { matchMainOverride = null },
                            label = { Text(stringResource(R.string.policy_follow_global)) }
                        )
                        FilterChip(
                            selected = matchMainOverride == true,
                            onClick = { matchMainOverride = true },
                            label = { Text(stringResource(R.string.policy_display_match_main)) }
                        )
                        FilterChip(
                            selected = matchMainOverride == false,
                            onClick = { matchMainOverride = false },
                            label = { Text(stringResource(R.string.policy_display_custom)) }
                        )
                    }
                    if (matchMainOverride == false) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedTextField(
                                value = widthText,
                                onValueChange = { widthText = it.filter(Char::isDigit).take(4) },
                                label = { Text(stringResource(R.string.policy_width_label)) },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier.weight(1f)
                            )
                            OutlinedTextField(
                                value = heightText,
                                onValueChange = { heightText = it.filter(Char::isDigit).take(4) },
                                label = { Text(stringResource(R.string.policy_height_label)) },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier.weight(1f)
                            )
                            OutlinedTextField(
                                value = dpiText,
                                onValueChange = { dpiText = it.filter(Char::isDigit).take(3) },
                                label = { Text(stringResource(R.string.policy_dpi_label)) },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier.weight(0.8f)
                            )
                        }
                        Text(
                            text = stringResource(R.string.policy_display_dpi_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = { onSave(null, null) }) {
                Text(stringResource(R.string.policy_reset_default))
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onDismiss) {
                    Text(stringResource(android.R.string.cancel))
                }
                TextButton(
                    onClick = {
                        val customSize = matchMainOverride == false
                        val w = if (customSize) {
                            StageConfig.sanitizeDimension(
                                widthText.toIntOrNull() ?: globalConfig.virtualWidth,
                                StageConfig.MIN_VIRTUAL_WIDTH,
                                StageConfig.MAX_VIRTUAL_WIDTH
                            )
                        } else null
                        val h = if (customSize) {
                            StageConfig.sanitizeDimension(
                                heightText.toIntOrNull() ?: globalConfig.virtualHeight,
                                StageConfig.MIN_VIRTUAL_HEIGHT,
                                StageConfig.MAX_VIRTUAL_HEIGHT
                            )
                        } else null
                        val d = if (customSize) {
                            (dpiText.toIntOrNull() ?: globalConfig.virtualDpi)
                                .coerceIn(StageConfig.MIN_VIRTUAL_DPI, StageConfig.MAX_VIRTUAL_DPI)
                        } else null
                        val result = AppStagePolicy(
                            muteOverride = muteOverride,
                            autoStageOnLeaveOverride = autoStageOverride,
                            matchMainDisplayOverride = matchMainOverride,
                            virtualWidth = w,
                            virtualHeight = h,
                            virtualDpi = d,
                            fpsLimitOverride = fpsOverride
                        )
                        val enableFlag = if (!isAutoStageEnabled && autoStageOverride == true && enableAutoStageOnSave) {
                            true
                        } else {
                            null
                        }
                        onSave(if (result.isDefault()) null else result, enableFlag)
                    }
                ) {
                    Text(stringResource(R.string.action_save))
                }
            }
        }
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PolicyTriStateRow(
    title: String,
    value: Boolean?,
    onChange: (Boolean?) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            FilterChip(
                selected = value == null,
                onClick = { onChange(null) },
                label = { Text(stringResource(R.string.policy_follow_global)) }
            )
            FilterChip(
                selected = value == true,
                onClick = { onChange(true) },
                label = { Text(stringResource(R.string.policy_force_on)) }
            )
            FilterChip(
                selected = value == false,
                onClick = { onChange(false) },
                label = { Text(stringResource(R.string.policy_force_off)) }
            )
        }
    }
}
