package com.midive.agent.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.midive.agent.R
import com.midive.agent.data.AgentSettings
import com.midive.agent.data.EDGE_VOICE_PRESETS
import com.midive.agent.data.GEMINI_VOICE_PRESETS
import com.midive.agent.data.GROQ_VOICE_PRESETS
import com.midive.agent.data.HighlightStyle
import com.midive.agent.data.LOCAL_WHISPER_MODELS
import com.midive.agent.data.ModelInfo
import com.midive.agent.data.PROVIDER_TEMPLATES
import com.midive.agent.data.ProviderConfig
import com.midive.agent.data.ProviderKind
import com.midive.agent.data.ReplyLanguage
import com.midive.agent.data.SpeechEngine
import com.midive.agent.data.VOICE_LANGUAGE_PRESETS
import com.midive.agent.data.VisionMode
import com.midive.agent.data.VoiceEngine
import com.midive.agent.data.modelInfoFor
import com.midive.agent.ui.theme.LocalMiDivePalette
import com.midive.agent.util.PermissionStatus
import java.util.UUID

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    settings: AgentSettings,
    permissions: PermissionStatus,
    systemVoices: List<String>,
    activeVoiceStatus: String,
    debugLogCount: Int,
    localWhisperDownloadedIds: Set<String>,
    localWhisperProgress: Map<String, Float>,
    localWhisperError: String,
    onBack: () -> Unit,
    onOpenPermissions: () -> Unit,
    onOpenDebugLog: () -> Unit,
    onAssistantNameChange: (String) -> Unit,
    onSetDefaultProvider: (String) -> Unit,
    onSelectModel: (String, String) -> Unit,
    onSaveProvider: (ProviderConfig, Boolean) -> Unit,
    onDeleteProvider: (String) -> Unit,
    onConfirmSensitiveChange: (Boolean) -> Unit,
    onTtsChange: (Boolean) -> Unit,
    onVoiceEngineChange: (VoiceEngine) -> Unit,
    onEdgeVoiceChange: (String) -> Unit,
    onGroqVoiceChange: (String) -> Unit,
    onGeminiVoiceChange: (String) -> Unit,
    onSystemVoiceChange: (String) -> Unit,
    onVoiceLanguageChange: (String) -> Unit,
    onReplyLanguageChange: (ReplyLanguage) -> Unit,
    onAddMemory: (String) -> Unit,
    onDeleteMemory: (String) -> Unit,
    onClearMemories: () -> Unit,
    onSpeechEngineChange: (SpeechEngine) -> Unit,
    onLocalWhisperModelChange: (String) -> Unit,
    onDownloadLocalWhisper: (String) -> Unit,
    onDeleteLocalWhisper: (String) -> Unit,
    onDownloadLanguagePack: () -> Unit,
    onShowListeningPillChange: (Boolean) -> Unit,
    onShowCursorChange: (Boolean) -> Unit,
    onScreenGuidanceChange: (Boolean) -> Unit,
    onHighlightStyleChange: (HighlightStyle) -> Unit,
    onKeepListeningChange: (Boolean) -> Unit,
    onVoiceBargeInChange: (Boolean) -> Unit,
    onVisionModeChange: (VisionMode) -> Unit,
    onMaxStepBudgetChange: (Int) -> Unit,
    onPreviewVoice: () -> Unit,
    onOverlayChange: (Boolean) -> Unit
) {
    val palette = LocalMiDivePalette.current
    var editingProvider by remember { mutableStateOf<ProviderConfig?>(null) }
    var isNewProvider by remember { mutableStateOf(false) }
    var modelPickerProvider by remember { mutableStateOf<ProviderConfig?>(null) }
    var infoPopupModel by remember { mutableStateOf<ModelInfo?>(null) }
    var pendingDeleteProvider by remember { mutableStateOf<ProviderConfig?>(null) }
    var newMemoryText by remember { mutableStateOf("") }

    val activeProvider = settings.activeProvider

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.canvas)
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding()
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
                text = "Settings",
                style = MaterialTheme.typography.titleLarge,
                color = palette.ink
            )
        }

        Spacer(modifier = Modifier.height(14.dp))

        // Assistant Name
        SectionLabel("Assistant Name")
        Spacer(modifier = Modifier.height(8.dp))
        MinimalInput(
            value = settings.assistantName,
            onValueChange = onAssistantNameChange,
            placeholder = "MiDive"
        )

        Spacer(modifier = Modifier.height(22.dp))

        // Active Model Card with HD Favicon + Info Popup
        if (activeProvider != null) {
            val activeMeta = modelInfoFor(activeProvider.activeModel)
            SectionLabel("Active Model")
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(palette.surface)
                    .border(1.dp, palette.border, RoundedCornerShape(12.dp))
                    .clickable { modelPickerProvider = activeProvider }
                    .padding(horizontal = 14.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                ProviderFavicon(
                    domain = activeProvider.faviconDomain(),
                    fallbackLabel = activeProvider.name,
                    size = 34.dp
                )
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = activeMeta?.label ?: activeProvider.activeModel.ifBlank { "Select model" },
                            style = MaterialTheme.typography.titleMedium,
                            color = palette.ink,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (activeMeta?.recommended == true) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(palette.accentGreenBg)
                                    .padding(horizontal = 7.dp, vertical = 2.dp)
                            ) {
                                Text(
                                    text = "Best",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = palette.accentGreenFg
                                )
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = if (activeMeta != null) {
                            "${activeMeta.inputTokens} in · ${activeMeta.outputTokens} out"
                        } else {
                            "${activeProvider.name} · ${activeProvider.activeModel}"
                        },
                        style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                        color = palette.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (activeMeta != null) {
                    Icon(
                        painter = painterResource(R.drawable.ic_info),
                        contentDescription = "Token limits",
                        tint = palette.muted,
                        modifier = Modifier
                            .size(20.dp)
                            .clickable { infoPopupModel = activeMeta }
                    )
                }
                Icon(
                    painter = painterResource(R.drawable.ic_chevron_right),
                    contentDescription = "Choose model",
                    tint = palette.muted,
                    modifier = Modifier.size(20.dp)
                )
            }
            Spacer(modifier = Modifier.height(22.dp))
        }

        // Providers Manager with HD Favicons
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            SectionLabel("Providers")
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(palette.surface)
                    .border(1.dp, palette.border, RoundedCornerShape(8.dp))
                    .clickable {
                        isNewProvider = true
                        editingProvider = ProviderConfig(
                            id = UUID.randomUUID().toString(),
                            name = "Groq",
                            kind = ProviderKind.OPENAI_COMPATIBLE,
                            baseUrl = "https://api.groq.com/openai/v1",
                            models = listOf("llama-3.3-70b-versatile", "llama-3.1-8b-instant"),
                            selectedModel = "llama-3.3-70b-versatile"
                        )
                    }
                    .padding(horizontal = 10.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_add),
                    contentDescription = null,
                    tint = palette.ink,
                    modifier = Modifier.size(16.dp)
                )
                Text(
                    text = "Add",
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.ink
                )
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(palette.surface)
                .border(1.dp, palette.border, RoundedCornerShape(12.dp))
        ) {
            settings.providers.forEachIndexed { idx, provider ->
                val isDefault = provider.id == settings.defaultProviderId
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onSetDefaultProvider(provider.id) }
                        .padding(horizontal = 14.dp, vertical = 13.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    ProviderFavicon(
                        domain = provider.faviconDomain(),
                        fallbackLabel = provider.name,
                        size = 30.dp
                    )

                    Column(modifier = Modifier.weight(1f)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = provider.name,
                                style = MaterialTheme.typography.titleMedium,
                                color = palette.ink,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(
                                        if (provider.hasKey) palette.accentGreenFg
                                        else palette.accentAmberFg
                                    )
                            )
                            if (isDefault) {
                                Text(
                                    text = "Default",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = palette.accentBlueFg
                                )
                            }
                        }
                        val metaLabel = modelInfoFor(provider.activeModel)?.label ?: provider.activeModel
                        Text(
                            text = if (metaLabel.isNotBlank()) metaLabel else "No model",
                            style = MaterialTheme.typography.labelMedium,
                            color = palette.muted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    Icon(
                        painter = painterResource(R.drawable.ic_edit),
                        contentDescription = "Edit",
                        tint = palette.muted,
                        modifier = Modifier
                            .size(20.dp)
                            .clickable {
                                isNewProvider = false
                                editingProvider = provider
                            }
                    )

                    if (settings.providers.size > 1) {
                        Icon(
                            painter = painterResource(R.drawable.ic_delete_outline),
                            contentDescription = "Delete",
                            tint = palette.muted,
                            modifier = Modifier
                                .size(20.dp)
                                .clickable { pendingDeleteProvider = provider }
                        )
                    }
                }
                if (idx < settings.providers.lastIndex) {
                    HorizontalDivider(color = palette.border)
                }
            }
        }

        Spacer(modifier = Modifier.height(22.dp))

        // Memory & Reply Language
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            SectionLabel("Memory")
            if (settings.memories.isNotEmpty()) {
                Text(
                    text = "Clear",
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.muted,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .clickable(onClick = onClearMemories)
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                )
            }
        }
        Spacer(modifier = Modifier.height(8.dp))
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(palette.surface)
                .border(1.dp, palette.border, RoundedCornerShape(12.dp))
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "Reply language",
                    style = MaterialTheme.typography.titleMedium,
                    color = palette.ink
                )
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                ReplyLanguage.entries.forEach { lang ->
                    val selected = settings.replyLanguage == lang
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(9.dp))
                            .background(if (selected) palette.primaryBg else palette.canvas)
                            .border(
                                1.dp,
                                if (selected) palette.primaryBg else palette.border,
                                RoundedCornerShape(9.dp)
                            )
                            .clickable { onReplyLanguageChange(lang) }
                            .padding(horizontal = 12.dp, vertical = 7.dp)
                    ) {
                        Text(
                            text = lang.label,
                            style = MaterialTheme.typography.labelMedium,
                            color = if (selected) palette.primaryFg else palette.ink
                        )
                    }
                }
            }
            HorizontalDivider(color = palette.border)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(modifier = Modifier.weight(1f)) {
                    MinimalInput(
                        value = newMemoryText,
                        onValueChange = { newMemoryText = it },
                        placeholder = "Add note"
                    )
                }
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(palette.primaryBg)
                        .clickable {
                            val trimmed = newMemoryText.trim()
                            if (trimmed.isNotEmpty()) {
                                onAddMemory(trimmed)
                                newMemoryText = ""
                            }
                        }
                        .padding(horizontal = 14.dp, vertical = 12.dp)
                ) {
                    Text(
                        text = "Add",
                        style = MaterialTheme.typography.labelMedium,
                        color = palette.primaryFg
                    )
                }
            }
            if (settings.memories.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    settings.memories.forEach { item ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(9.dp))
                                .background(palette.canvas)
                                .border(1.dp, palette.border, RoundedCornerShape(9.dp))
                                .padding(horizontal = 12.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = item.text,
                                style = MaterialTheme.typography.bodyMedium,
                                color = palette.ink,
                                modifier = Modifier.weight(1f)
                            )
                            Icon(
                                painter = painterResource(R.drawable.ic_delete_outline),
                                contentDescription = "Delete",
                                tint = palette.muted,
                                modifier = Modifier
                                    .size(18.dp)
                                    .clickable { onDeleteMemory(item.id) }
                            )
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(22.dp))

        // Voice Language + Offline Pack Download
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            SectionLabel("Speech Language")
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(palette.surface)
                    .border(1.dp, palette.border, RoundedCornerShape(8.dp))
                    .clickable(onClick = onDownloadLanguagePack)
                    .padding(horizontal = 10.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_download),
                    contentDescription = "Download pack",
                    tint = palette.ink,
                    modifier = Modifier.size(15.dp)
                )
                Text(
                    text = "Packs",
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.ink
                )
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        // Speech Recognition Engine selector (Auto / whisper.cpp / Gemini STT / Whisper / Google)
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            SpeechEngine.entries.forEach { engine ->
                val selected = settings.speechEngine == engine
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(9.dp))
                        .background(if (selected) palette.primaryBg else palette.surface)
                        .border(
                            1.dp,
                            if (selected) palette.primaryBg else palette.border,
                            RoundedCornerShape(9.dp)
                        )
                        .clickable { onSpeechEngineChange(engine) }
                        .padding(horizontal = 11.dp, vertical = 7.dp)
                ) {
                    Text(
                        text = engine.label,
                        style = MaterialTheme.typography.labelMedium,
                        color = if (selected) palette.primaryFg else palette.ink
                    )
                }
            }
        }

        if (settings.speechEngine == SpeechEngine.LOCAL_WHISPER || settings.speechEngine == SpeechEngine.AUTO) {
            Spacer(modifier = Modifier.height(8.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(palette.surface)
                    .border(1.dp, palette.border, RoundedCornerShape(12.dp))
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (localWhisperError.isNotBlank()) {
                    Text(
                        text = localWhisperError,
                        style = MaterialTheme.typography.labelMedium,
                        color = palette.accentAmberFg
                    )
                }
                LOCAL_WHISPER_MODELS.forEach { model ->
                    val downloaded = localWhisperDownloadedIds.contains(model.id)
                    val progress = localWhisperProgress[model.id]
                    val selected = settings.localWhisperModelId == model.id
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (selected) palette.canvas else palette.surface)
                            .border(
                                1.dp,
                                if (selected) palette.primaryBg else palette.border,
                                RoundedCornerShape(10.dp)
                            )
                            .clickable {
                                if (downloaded) {
                                    onLocalWhisperModelChange(model.id)
                                } else if (progress == null) {
                                    onLocalWhisperModelChange(model.id)
                                    onDownloadLocalWhisper(model.id)
                                }
                            }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "${model.label} · ${model.note}",
                                style = MaterialTheme.typography.labelLarge,
                                color = palette.ink
                            )
                            Text(
                                text = when {
                                    progress != null -> "Downloading ${(progress * 100).toInt()}%"
                                    downloaded -> "Ready offline · ${model.sizeMb} MB"
                                    else -> "${model.sizeMb} MB · Tap to download"
                                },
                                style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                                color = if (downloaded) palette.accentGreenFg else palette.muted
                            )
                        }
                        if (progress != null) {
                            Text(
                                text = "${(progress * 100).toInt()}%",
                                style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                                color = palette.accentBlueFg
                            )
                        } else if (downloaded) {
                            if (selected) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_check),
                                    contentDescription = "Selected",
                                    tint = palette.ink,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            Icon(
                                painter = painterResource(R.drawable.ic_delete_outline),
                                contentDescription = "Delete model",
                                tint = palette.muted,
                                modifier = Modifier
                                    .size(18.dp)
                                    .clickable { onDeleteLocalWhisper(model.id) }
                            )
                        } else {
                            Icon(
                                painter = painterResource(R.drawable.ic_download),
                                contentDescription = "Download",
                                tint = palette.ink,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        FlowRow(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(palette.surface)
                .border(1.dp, palette.border, RoundedCornerShape(12.dp))
                .padding(horizontal = 14.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            VOICE_LANGUAGE_PRESETS.forEach { lang ->
                val selected = settings.voiceLanguageTag == lang.tag
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(9.dp))
                        .background(if (selected) palette.primaryBg else palette.canvas)
                        .border(
                            1.dp,
                            if (selected) palette.primaryBg else palette.border,
                            RoundedCornerShape(9.dp)
                        )
                        .clickable { onVoiceLanguageChange(lang.tag) }
                        .padding(horizontal = 11.dp, vertical = 7.dp)
                ) {
                    Text(
                        text = lang.label,
                        style = MaterialTheme.typography.labelMedium,
                        color = if (selected) palette.primaryFg else palette.ink
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(22.dp))

        // Controls
        SectionLabel("Controls")
        Spacer(modifier = Modifier.height(8.dp))
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(palette.surface)
                .border(1.dp, palette.border, RoundedCornerShape(12.dp))
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onOpenPermissions)
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_shield),
                    contentDescription = null,
                    tint = if (permissions.allGranted) palette.accentGreenFg else palette.accentAmberFg,
                    modifier = Modifier.size(20.dp)
                )
                Text(
                    text = "Permissions",
                    style = MaterialTheme.typography.titleMedium,
                    color = palette.ink,
                    modifier = Modifier.weight(1f)
                )
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(
                            if (permissions.allGranted) palette.accentGreenBg else palette.accentAmberBg
                        )
                        .padding(horizontal = 10.dp, vertical = 4.dp)
                ) {
                    Text(
                        text = "${permissions.grantedCount}/${permissions.totalCount}",
                        style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                        color = if (permissions.allGranted) palette.accentGreenFg else palette.accentAmberFg
                    )
                }
                Icon(
                    painter = painterResource(R.drawable.ic_chevron_right),
                    contentDescription = null,
                    tint = palette.muted,
                    modifier = Modifier.size(18.dp)
                )
            }
            HorizontalDivider(color = palette.border)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onOpenDebugLog)
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_log),
                    contentDescription = null,
                    tint = palette.ink,
                    modifier = Modifier.size(20.dp)
                )
                Text(
                    text = "Debug log",
                    style = MaterialTheme.typography.titleMedium,
                    color = palette.ink,
                    modifier = Modifier.weight(1f)
                )
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(palette.canvas)
                        .border(1.dp, palette.border, RoundedCornerShape(999.dp))
                        .padding(horizontal = 10.dp, vertical = 4.dp)
                ) {
                    Text(
                        text = debugLogCount.toString(),
                        style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                        color = palette.muted
                    )
                }
                Icon(
                    painter = painterResource(R.drawable.ic_chevron_right),
                    contentDescription = null,
                    tint = palette.muted,
                    modifier = Modifier.size(18.dp)
                )
            }
            HorizontalDivider(color = palette.border)
            ToggleRow(
                label = "Floating agent",
                checked = settings.overlayEnabled,
                onCheckedChange = onOverlayChange
            )
            HorizontalDivider(color = palette.border)
            ToggleRow(
                label = "Confirm sensitive",
                checked = settings.confirmSensitive,
                onCheckedChange = onConfirmSensitiveChange
            )
            HorizontalDivider(color = palette.border)
            ToggleRow(
                label = "Listening pill",
                checked = settings.showListeningPill,
                onCheckedChange = onShowListeningPillChange
            )
            HorizontalDivider(color = palette.border)
            ToggleRow(
                label = "Agent cursor",
                checked = settings.showCursor,
                onCheckedChange = onShowCursorChange
            )
            HorizontalDivider(color = palette.border)
            ToggleRow(
                label = "Screen guidance",
                checked = settings.screenGuidanceEnabled,
                onCheckedChange = onScreenGuidanceChange
            )
            if (settings.screenGuidanceEnabled) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    HighlightStyle.entries.forEach { style ->
                        val selected = settings.highlightStyle == style
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (selected) palette.primaryBg else palette.canvas)
                                .border(
                                    1.dp,
                                    if (selected) palette.primaryBg else palette.border,
                                    RoundedCornerShape(8.dp)
                                )
                                .clickable { onHighlightStyleChange(style) }
                                .padding(horizontal = 11.dp, vertical = 6.dp)
                        ) {
                            Text(
                                text = style.label,
                                style = MaterialTheme.typography.labelMedium,
                                color = if (selected) palette.primaryFg else palette.ink
                            )
                        }
                    }
                }
            }
            HorizontalDivider(color = palette.border)
            ToggleRow(
                label = "Keep listening",
                checked = settings.keepListening,
                onCheckedChange = onKeepListeningChange
            )
            HorizontalDivider(color = palette.border)
            ToggleRow(
                label = "Voice interrupt",
                checked = settings.voiceBargeIn,
                onCheckedChange = onVoiceBargeInChange
            )
            HorizontalDivider(color = palette.border)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "Vision mode",
                    style = MaterialTheme.typography.titleMedium,
                    color = palette.ink
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    VisionMode.entries.forEach { mode ->
                        val selected = settings.visionMode == mode
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (selected) palette.primaryBg else palette.canvas)
                                .border(
                                    1.dp,
                                    if (selected) palette.primaryBg else palette.border,
                                    RoundedCornerShape(8.dp)
                                )
                                .clickable { onVisionModeChange(mode) }
                                .padding(horizontal = 10.dp, vertical = 6.dp)
                        ) {
                            Text(
                                text = mode.label,
                                style = MaterialTheme.typography.labelMedium,
                                color = if (selected) palette.primaryFg else palette.ink
                            )
                        }
                    }
                }
            }
            HorizontalDivider(color = palette.border)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "Step budget",
                    style = MaterialTheme.typography.titleMedium,
                    color = palette.ink
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(15, 20, 30, 40).forEach { budget ->
                        val selected = settings.maxStepBudget == budget
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (selected) palette.primaryBg else palette.canvas)
                                .border(
                                    1.dp,
                                    if (selected) palette.primaryBg else palette.border,
                                    RoundedCornerShape(8.dp)
                                )
                                .clickable { onMaxStepBudgetChange(budget) }
                                .padding(horizontal = 10.dp, vertical = 6.dp)
                        ) {
                            Text(
                                text = budget.toString(),
                                style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                                color = if (selected) palette.primaryFg else palette.ink
                            )
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(22.dp))

        // Reply Voice (Edge Neural + System)
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            SectionLabel("Reply Voice")
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(palette.surface)
                    .border(1.dp, palette.border, RoundedCornerShape(8.dp))
                    .clickable(onClick = onPreviewVoice)
                    .padding(horizontal = 10.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_play_arrow),
                    contentDescription = "Preview",
                    tint = palette.ink,
                    modifier = Modifier.size(16.dp)
                )
                Text(
                    text = "Preview",
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.ink
                )
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(palette.surface)
                .border(1.dp, palette.border, RoundedCornerShape(12.dp))
        ) {
            if (activeVoiceStatus.isNotBlank()) {
                Text(
                    text = activeVoiceStatus,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (activeVoiceStatus.contains("fail", ignoreCase = true) ||
                        activeVoiceStatus.contains("error", ignoreCase = true) ||
                        activeVoiceStatus.contains("fallback", ignoreCase = true) ||
                        activeVoiceStatus.contains("download", ignoreCase = true)
                    ) palette.accentAmberFg else palette.accentGreenFg,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp)
                )
            }
            ToggleRow(
                label = "Spoken reply",
                checked = settings.ttsEnabled,
                onCheckedChange = onTtsChange
            )
            HorizontalDivider(color = palette.border)
            FlowRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                VoiceEngine.entries.forEach { engine ->
                    val selected = settings.voiceEngine == engine
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(9.dp))
                            .background(if (selected) palette.primaryBg else palette.canvas)
                            .border(
                                1.dp,
                                if (selected) palette.primaryBg else palette.border,
                                RoundedCornerShape(9.dp)
                            )
                            .clickable { onVoiceEngineChange(engine) }
                            .padding(horizontal = 12.dp, vertical = 8.dp)
                    ) {
                        Text(
                            text = engine.label,
                            style = MaterialTheme.typography.labelMedium,
                            color = if (selected) palette.primaryFg else palette.ink
                        )
                    }
                }
            }
            HorizontalDivider(color = palette.border)
            FlowRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                when (settings.voiceEngine) {
                    VoiceEngine.EDGE_TTS -> {
                        EDGE_VOICE_PRESETS.forEach { voice ->
                            val selected = settings.edgeVoiceId == voice.id
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(9.dp))
                                    .background(if (selected) palette.primaryBg else palette.canvas)
                                    .border(
                                        1.dp,
                                        if (selected) palette.primaryBg else palette.border,
                                        RoundedCornerShape(9.dp)
                                    )
                                    .clickable { onEdgeVoiceChange(voice.id) }
                                    .padding(horizontal = 11.dp, vertical = 7.dp)
                            ) {
                                Text(
                                    text = "${voice.label} · ${voice.locale}",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (selected) palette.primaryFg else palette.ink
                                )
                            }
                        }
                    }
                    VoiceEngine.GROQ_ORPHEUS -> {
                        GROQ_VOICE_PRESETS.forEach { voice ->
                            val selected = settings.groqVoiceId == voice.id
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(9.dp))
                                    .background(if (selected) palette.primaryBg else palette.canvas)
                                    .border(
                                        1.dp,
                                        if (selected) palette.primaryBg else palette.border,
                                        RoundedCornerShape(9.dp)
                                    )
                                    .clickable { onGroqVoiceChange(voice.id) }
                                    .padding(horizontal = 11.dp, vertical = 7.dp)
                            ) {
                                Text(
                                    text = "${voice.label} · ${voice.locale}",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (selected) palette.primaryFg else palette.ink
                                )
                            }
                        }
                    }
                    VoiceEngine.GEMINI_TTS -> {
                        GEMINI_VOICE_PRESETS.forEach { voice ->
                            val selected = settings.geminiVoiceId == voice.id
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(9.dp))
                                    .background(if (selected) palette.primaryBg else palette.canvas)
                                    .border(
                                        1.dp,
                                        if (selected) palette.primaryBg else palette.border,
                                        RoundedCornerShape(9.dp)
                                    )
                                    .clickable { onGeminiVoiceChange(voice.id) }
                                    .padding(horizontal = 11.dp, vertical = 7.dp)
                            ) {
                                Text(
                                    text = "${voice.label} · ${voice.locale}",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (selected) palette.primaryFg else palette.ink
                                )
                            }
                        }
                    }
                    VoiceEngine.SYSTEM_TTS -> {
                    if (systemVoices.isEmpty()) {
                        Text(
                            text = "Default system voice",
                            style = MaterialTheme.typography.bodyMedium,
                            color = palette.muted
                        )
                    } else {
                        systemVoices.take(10).forEach { voiceName ->
                            val selected = settings.systemVoiceName == voiceName
                            val short = voiceName.substringAfterLast("-").take(14)
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(9.dp))
                                    .background(if (selected) palette.primaryBg else palette.canvas)
                                    .border(
                                        1.dp,
                                        if (selected) palette.primaryBg else palette.border,
                                        RoundedCornerShape(9.dp)
                                    )
                                    .clickable { onSystemVoiceChange(voiceName) }
                                    .padding(horizontal = 11.dp, vertical = 7.dp)
                            ) {
                                Text(
                                    text = short,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (selected) palette.primaryFg else palette.ink
                                )
                            }
                        }
                    }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(34.dp))
    }

    // Model Info Popup (Input / Output Token Limits & Quotas)
    val info = infoPopupModel
    if (info != null) {
        AlertDialog(
            onDismissRequest = { infoPopupModel = null },
            containerColor = palette.surface,
            titleContentColor = palette.ink,
            textContentColor = palette.ink,
            title = {
                Text(text = info.label, style = MaterialTheme.typography.titleLarge)
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    InfoRow("Model ID", info.id)
                    InfoRow("Input limit", "${info.inputTokens} tokens")
                    InfoRow("Output limit", "${info.outputTokens} tokens")
                    InfoRow("RPM / TPM / RPD", "${info.rpm} / ${info.tpm} / ${info.rpd}")
                    InfoRow("Thinking", info.thinking)
                    InfoRow("Tag", info.badge)
                }
            },
            confirmButton = {
                TextButton(onClick = { infoPopupModel = null }) {
                    Text("Close", color = palette.ink)
                }
            }
        )
    }

    // Model Picker Sheet with Info icon on every row
    val pickerProvider = modelPickerProvider
    if (pickerProvider != null) {
        ModalBottomSheet(
            onDismissRequest = { modelPickerProvider = null },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = palette.surface,
            contentColor = palette.ink
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp)
                    .padding(bottom = 24.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    ProviderFavicon(
                        domain = pickerProvider.faviconDomain(),
                        fallbackLabel = pickerProvider.name,
                        size = 28.dp
                    )
                    Text(
                        text = "${pickerProvider.name} Models",
                        style = MaterialTheme.typography.titleLarge,
                        color = palette.ink
                    )
                }
                Spacer(modifier = Modifier.height(12.dp))
                LazyColumn(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(pickerProvider.models) { modelId ->
                        val meta = modelInfoFor(modelId)
                        val selected = pickerProvider.activeModel == modelId
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(if (selected) palette.canvas else palette.surface)
                                .border(
                                    1.dp,
                                    if (selected) palette.primaryBg else palette.border,
                                    RoundedCornerShape(12.dp)
                                )
                                .clickable {
                                    onSelectModel(pickerProvider.id, modelId)
                                    modelPickerProvider = null
                                }
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Text(
                                        text = meta?.label ?: modelId,
                                        style = MaterialTheme.typography.titleMedium,
                                        color = palette.ink,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    if (meta != null) {
                                        Box(
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(6.dp))
                                                .background(
                                                    if (meta.recommended) palette.accentGreenBg
                                                    else palette.canvas
                                                )
                                                .padding(horizontal = 7.dp, vertical = 2.dp)
                                        ) {
                                            Text(
                                                text = meta.badge,
                                                style = MaterialTheme.typography.labelMedium,
                                                color = if (meta.recommended) palette.accentGreenFg else palette.muted
                                            )
                                        }
                                    }
                                }
                                Spacer(modifier = Modifier.height(3.dp))
                                Text(
                                    text = if (meta != null) {
                                        "${meta.inputTokens} in · ${meta.outputTokens} out"
                                    } else {
                                        modelId
                                    },
                                    style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                                    color = palette.muted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            if (meta != null) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_info),
                                    contentDescription = "Info",
                                    tint = palette.muted,
                                    modifier = Modifier
                                        .size(20.dp)
                                        .clickable { infoPopupModel = meta }
                                )
                            }
                            if (selected) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_check),
                                    contentDescription = "Selected",
                                    tint = palette.ink,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    // Provider Delete Confirmation Dialog
    val delProvider = pendingDeleteProvider
    if (delProvider != null) {
        AlertDialog(
            onDismissRequest = { pendingDeleteProvider = null },
            containerColor = palette.surface,
            titleContentColor = palette.ink,
            textContentColor = palette.muted,
            title = { Text("Delete provider?", style = MaterialTheme.typography.titleLarge) },
            text = { Text("Remove ${delProvider.name} and its saved key?") },
            dismissButton = {
                TextButton(onClick = { pendingDeleteProvider = null }) {
                    Text("Cancel", color = palette.muted)
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        onDeleteProvider(delProvider.id)
                        pendingDeleteProvider = null
                    }
                ) {
                    Text("Delete", color = palette.accentRedFg)
                }
            }
        )
    }

    // Provider Editor Bottom Sheet
    val target = editingProvider
    if (target != null) {
        ModalBottomSheet(
            onDismissRequest = { editingProvider = null },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = palette.surface,
            contentColor = palette.ink
        ) {
            ProviderEditorContent(
                initial = target,
                isNew = isNewProvider,
                onSave = { updated, makeDefault ->
                    onSaveProvider(updated, makeDefault)
                    editingProvider = null
                },
                onCancel = { editingProvider = null }
            )
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    val palette = LocalMiDivePalette.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = palette.muted
        )
        Text(
            text = value,
            style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
            color = palette.ink,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProviderEditorContent(
    initial: ProviderConfig,
    isNew: Boolean,
    onSave: (ProviderConfig, Boolean) -> Unit,
    onCancel: () -> Unit
) {
    val palette = LocalMiDivePalette.current
    var name by remember(initial.id) { mutableStateOf(initial.name) }
    var kind by remember(initial.id) { mutableStateOf(initial.kind) }
    var baseUrl by remember(initial.id) { mutableStateOf(initial.baseUrl) }
    var apiKey by remember(initial.id) { mutableStateOf(initial.apiKey) }
    var models by remember(initial.id) { mutableStateOf(initial.models) }
    var selectedModel by remember(initial.id) { mutableStateOf(initial.activeModel) }
    var newModelText by remember(initial.id) { mutableStateOf("") }
    var showKey by remember(initial.id) { mutableStateOf(false) }
    var makeDefault by remember(initial.id) { mutableStateOf(isNew) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp)
            .padding(bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        val previewConfig = ProviderConfig(
            id = initial.id,
            name = name,
            kind = kind,
            baseUrl = baseUrl
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            ProviderFavicon(
                domain = previewConfig.faviconDomain(),
                fallbackLabel = name,
                size = 34.dp
            )
            Text(
                text = if (isNew) "Add provider" else "Edit provider",
                style = MaterialTheme.typography.titleLarge,
                color = palette.ink
            )
        }

        if (isNew) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                PROVIDER_TEMPLATES.forEach { tpl ->
                    val active = name.equals(tpl.name, ignoreCase = true)
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (active) palette.primaryBg else palette.canvas)
                            .border(1.dp, if (active) palette.primaryBg else palette.border, RoundedCornerShape(8.dp))
                            .clickable {
                                name = tpl.name
                                kind = tpl.kind
                                baseUrl = tpl.baseUrl
                                models = tpl.models
                                selectedModel = tpl.models.firstOrNull().orEmpty()
                            }
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Text(
                            text = tpl.name,
                            style = MaterialTheme.typography.labelMedium,
                            color = if (active) palette.primaryFg else palette.ink
                        )
                    }
                }
            }
        }

        FieldLabel("Name")
        MinimalInput(value = name, onValueChange = { name = it }, placeholder = "Provider name")

        FieldLabel("API Type")
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ProviderKind.entries.forEach { option ->
                val active = kind == option
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(if (active) palette.primaryBg else palette.canvas)
                        .border(1.dp, if (active) palette.primaryBg else palette.border, RoundedCornerShape(8.dp))
                        .clickable { kind = option }
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                ) {
                    Text(
                        text = option.label,
                        style = MaterialTheme.typography.labelMedium,
                        color = if (active) palette.primaryFg else palette.ink
                    )
                }
            }
        }

        FieldLabel("Base URL")
        MinimalInput(value = baseUrl, onValueChange = { baseUrl = it }, placeholder = "https://...")

        FieldLabel("API Key")
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(palette.canvas)
                .border(1.dp, palette.border, RoundedCornerShape(10.dp))
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            BasicTextField(
                value = apiKey,
                onValueChange = { apiKey = it },
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = palette.ink),
                cursorBrush = SolidColor(palette.ink),
                visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                modifier = Modifier.weight(1f),
                decorationBox = { inner ->
                    if (apiKey.isEmpty()) {
                        Text(
                            text = "Paste API key",
                            style = MaterialTheme.typography.bodyMedium,
                            color = palette.muted
                        )
                    }
                    inner()
                }
            )
            Icon(
                painter = painterResource(if (showKey) R.drawable.ic_visibility_off else R.drawable.ic_visibility),
                contentDescription = "Toggle key",
                tint = palette.muted,
                modifier = Modifier
                    .size(20.dp)
                    .clickable { showKey = !showKey }
            )
        }

        FieldLabel("Models")
        if (models.isNotEmpty()) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                models.forEach { m ->
                    val active = selectedModel == m
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (active) palette.primaryBg else palette.canvas)
                            .border(1.dp, if (active) palette.primaryBg else palette.border, RoundedCornerShape(8.dp))
                            .clickable { selectedModel = m }
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = modelInfoFor(m)?.label ?: m,
                            style = MaterialTheme.typography.labelMedium,
                            color = if (active) palette.primaryFg else palette.ink,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (models.size > 1) {
                            Icon(
                                painter = painterResource(R.drawable.ic_close),
                                contentDescription = "Remove model",
                                tint = if (active) palette.primaryFg.copy(alpha = 0.7f) else palette.muted,
                                modifier = Modifier
                                    .size(13.dp)
                                    .clickable {
                                        val next = models.filterNot { it == m }
                                        models = next
                                        if (selectedModel == m) {
                                            selectedModel = next.firstOrNull().orEmpty()
                                        }
                                    }
                            )
                        }
                    }
                }
            }
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(modifier = Modifier.weight(1f)) {
                MinimalInput(
                    value = newModelText,
                    onValueChange = { newModelText = it },
                    placeholder = "Add model ID"
                )
            }
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(palette.canvas)
                    .border(1.dp, palette.border, RoundedCornerShape(10.dp))
                    .clickable {
                        val trimmed = newModelText.trim()
                        if (trimmed.isNotEmpty()) {
                            if (!models.contains(trimmed)) models = models + trimmed
                            selectedModel = trimmed
                            newModelText = ""
                        }
                    }
                    .padding(horizontal = 14.dp, vertical = 12.dp)
            ) {
                Text(
                    text = "Add",
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.ink
                )
            }
        }

        ToggleRow(
            label = "Set as default",
            checked = makeDefault,
            onCheckedChange = { makeDefault = it }
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(10.dp))
                    .background(palette.canvas)
                    .border(1.dp, palette.border, RoundedCornerShape(10.dp))
                    .clickable(onClick = onCancel)
                    .padding(vertical = 12.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "Cancel",
                    style = MaterialTheme.typography.labelLarge,
                    color = palette.ink
                )
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(10.dp))
                    .background(palette.primaryBg)
                    .clickable {
                        val pending = newModelText.trim()
                        val finalModels = if (pending.isNotEmpty() && !models.contains(pending)) {
                            models + pending
                        } else {
                            models
                        }
                        val finalSelected = pending.ifEmpty {
                            selectedModel.ifEmpty { finalModels.firstOrNull().orEmpty() }
                        }
                        onSave(
                            initial.copy(
                                name = name,
                                kind = kind,
                                baseUrl = baseUrl,
                                apiKey = apiKey,
                                models = finalModels,
                                selectedModel = finalSelected
                            ),
                            makeDefault
                        )
                    }
                    .padding(vertical = 12.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "Save",
                    style = MaterialTheme.typography.labelLarge,
                    color = palette.primaryFg
                )
            }
        }
    }
}

@Composable
private fun MinimalInput(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String
) {
    val palette = LocalMiDivePalette.current
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(palette.canvas)
            .border(1.dp, palette.border, RoundedCornerShape(10.dp))
            .padding(horizontal = 14.dp, vertical = 12.dp)
    ) {
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyMedium.copy(color = palette.ink),
            cursorBrush = SolidColor(palette.ink),
            modifier = Modifier.fillMaxWidth(),
            decorationBox = { inner ->
                if (value.isEmpty()) {
                    Text(
                        text = placeholder,
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.muted
                    )
                }
                inner()
            }
        )
    }
}

@Composable
private fun SectionLabel(text: String) {
    val palette = LocalMiDivePalette.current
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = palette.muted
    )
}

@Composable
private fun FieldLabel(text: String) {
    val palette = LocalMiDivePalette.current
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = palette.muted
    )
}

@Composable
private fun ToggleRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    val palette = LocalMiDivePalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.titleMedium,
            color = palette.ink
        )
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = palette.primaryFg,
                checkedTrackColor = palette.primaryBg,
                uncheckedThumbColor = palette.muted,
                uncheckedTrackColor = palette.canvas,
                uncheckedBorderColor = palette.border
            )
        )
    }
}
