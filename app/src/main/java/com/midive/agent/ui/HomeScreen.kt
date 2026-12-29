package com.midive.agent.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.midive.agent.R
import com.midive.agent.agent.AgentUiState
import com.midive.agent.data.AgentSession
import com.midive.agent.data.AgentStatus
import com.midive.agent.data.AgentTask
import com.midive.agent.data.MessageRole
import com.midive.agent.data.ProviderConfig
import com.midive.agent.data.SessionMessage
import com.midive.agent.data.TaskStatus
import com.midive.agent.data.modelInfoFor
import com.midive.agent.ui.theme.LocalMiDivePalette
import com.midive.agent.util.PermissionStatus
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun HomeScreen(
    assistantName: String,
    state: AgentUiState,
    permissions: PermissionStatus,
    activeProvider: ProviderConfig?,
    sessions: List<AgentSession>,
    activeSession: AgentSession?,
    activeTask: AgentTask? = null,
    onMicTap: () -> Unit,
    onRunCommand: (String) -> Unit,
    onResumeTask: () -> Unit = {},
    onDismissTask: () -> Unit = {},
    onNewSession: () -> Unit,
    onOpenSession: (String) -> Unit,
    onDeleteSession: (String) -> Unit,
    onClearSessions: () -> Unit,
    onOpenPermissions: () -> Unit,
    onOpenSettings: () -> Unit
) {
    val palette = LocalMiDivePalette.current
    var showInput by remember { mutableStateOf(false) }
    var typedCommand by remember { mutableStateOf("") }
    var drawerOpen by remember { mutableStateOf(false) }
    var pendingDeleteSession by remember { mutableStateOf<AgentSession?>(null) }
    var pendingClearAll by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()

    BackHandler(enabled = drawerOpen) {
        drawerOpen = false
    }

    val messages = activeSession?.messages.orEmpty()
    val showLiveAgentBubble = state.summary.isNotBlank() &&
        (state.isSpeaking || state.status == AgentStatus.DONE) &&
        messages.lastOrNull()?.let { it.role == MessageRole.AGENT && it.text == state.summary } != true

    LaunchedEffect(messages.size, showLiveAgentBubble, state.summary) {
        val count = messages.size + (if (showLiveAgentBubble) 1 else 0)
        if (count > 0) {
            listState.animateScrollToItem(count - 1)
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        // Main Home Screen
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(palette.canvas)
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Minimal Top Bar: Three-bar menu left + New session icon right
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(64.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                TopIconButton(
                    iconRes = R.drawable.ic_menu,
                    contentDescription = "Menu",
                    showBadge = !permissions.allGranted,
                    onClick = { drawerOpen = true }
                )

                // Subtle active provider/model chip centered cleanly
                if (activeProvider != null && activeProvider.activeModel.isNotBlank()) {
                    val shortModel = modelInfoFor(activeProvider.activeModel)?.label ?: activeProvider.activeModel
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(palette.surface)
                            .border(1.dp, palette.border, RoundedCornerShape(999.dp))
                            .clickable(onClick = onOpenSettings)
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        ProviderFavicon(
                            domain = activeProvider.faviconDomain(),
                            fallbackLabel = activeProvider.name,
                            size = 18.dp
                        )
                        Text(
                            text = shortModel,
                            style = MaterialTheme.typography.labelMedium,
                            color = palette.muted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.widthIn(max = 150.dp)
                        )
                    }
                }

                TopIconButton(
                    iconRes = R.drawable.ic_add,
                    contentDescription = "New session",
                    showBadge = false,
                    onClick = onNewSession
                )
            }

            // Main Area: Active session feed OR spacious calm status
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentAlignment = Alignment.Center
            ) {
                if (messages.isEmpty()) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        StatusPill(state = state, permissions = permissions)
                        val headlineText = when (state.status) {
                            AgentStatus.IDLE -> if (permissions.allGranted) "Ready" else "Setup required"
                            AgentStatus.LISTENING -> state.partialTranscript.ifBlank { "Listening" }
                            AgentStatus.THINKING, AgentStatus.ACTING -> state.currentCommand
                            AgentStatus.SPEAKING -> state.summary.ifBlank { "Speaking" }
                            AgentStatus.AWAITING_CONFIRM -> state.confirmRequest?.reason.orEmpty().ifBlank { "Confirm action" }
                            AgentStatus.DONE -> state.summary.ifBlank { "Done" }
                            AgentStatus.ERROR -> state.error.ifBlank { "Error" }
                        }
                        AnimatedContent(
                            targetState = headlineText,
                            transitionSpec = { fadeIn(tween(160)) togetherWith fadeOut(tween(120)) },
                            label = "headline"
                        ) { text ->
                            Text(
                                text = text,
                                style = MaterialTheme.typography.headlineLarge.copy(
                                    fontSize = if (text.length > 34) 22.sp else 28.sp,
                                    lineHeight = if (text.length > 34) 30.sp else 36.sp
                                ),
                                color = if (state.status == AgentStatus.IDLE) palette.ink.copy(alpha = 0.9f) else palette.ink,
                                textAlign = TextAlign.Center,
                                maxLines = 4,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 8.dp)
                            )
                        }
                        if (!permissions.allGranted && state.status == AgentStatus.IDLE) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(palette.surface)
                                    .border(1.dp, palette.border, RoundedCornerShape(10.dp))
                                    .clickable(onClick = onOpenPermissions)
                                    .padding(horizontal = 16.dp, vertical = 9.dp)
                            ) {
                                Text(
                                    text = "Permissions  ${permissions.grantedCount}/${permissions.totalCount}",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = palette.ink
                                )
                            }
                        }
                    }
                } else {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(messages, key = { it.id }) { msg ->
                            SessionMessageBubble(msg = msg)
                        }
                        if (showLiveAgentBubble) {
                            item(key = "agent_live_reply") {
                                Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
                                    Box(
                                        modifier = Modifier
                                            .widthIn(max = 280.dp)
                                            .clip(RoundedCornerShape(14.dp, 14.dp, 14.dp, 4.dp))
                                            .background(palette.surface)
                                            .border(1.dp, palette.border, RoundedCornerShape(14.dp, 14.dp, 14.dp, 4.dp))
                                            .padding(horizontal = 14.dp, vertical = 10.dp)
                                    ) {
                                        Text(
                                            text = state.summary,
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = palette.ink
                                        )
                                    }
                                }
                            }
                        }
                        if (state.isListening && state.partialTranscript.isNotBlank()) {
                            item(key = "partial_live") {
                                Box(
                                    modifier = Modifier.fillMaxWidth(),
                                    contentAlignment = Alignment.CenterEnd
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .widthIn(max = 280.dp)
                                            .clip(RoundedCornerShape(14.dp, 14.dp, 4.dp, 14.dp))
                                            .background(palette.accentBlueBg)
                                            .padding(horizontal = 14.dp, vertical = 9.dp)
                                    ) {
                                        Text(
                                            text = state.partialTranscript,
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = palette.accentBlueFg
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Paused / waiting persisted task bar (survives app/service restarts; asks before resuming)
            val resumable = activeTask?.takeIf {
                (it.status == TaskStatus.PAUSED || it.status == TaskStatus.WAITING_USER) &&
                    !state.isRunning &&
                    !state.isListening
            }
            AnimatedVisibility(
                visible = resumable != null,
                enter = fadeIn(tween(180)),
                exit = fadeOut(tween(140))
            ) {
                if (resumable != null) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 10.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(palette.surface)
                            .border(1.dp, palette.border, RoundedCornerShape(12.dp))
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = resumable.originalGoal,
                                style = MaterialTheme.typography.labelLarge,
                                color = palette.ink,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = "Step ${resumable.lastStepIndex}/${resumable.stepBudget} · Paused",
                                style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                                color = palette.muted,
                                maxLines = 1
                            )
                        }
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(palette.canvas)
                                .border(1.dp, palette.border, RoundedCornerShape(8.dp))
                                .clickable(onClick = onDismissTask)
                                .padding(horizontal = 10.dp, vertical = 6.dp)
                        ) {
                            Text("Dismiss", style = MaterialTheme.typography.labelMedium, color = palette.muted)
                        }
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(palette.primaryBg)
                                .clickable(onClick = onResumeTask)
                                .padding(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Text("Resume", style = MaterialTheme.typography.labelMedium, color = palette.primaryFg)
                        }
                    }
                }
            }

            // Inline confirmation controls when needed
            AnimatedVisibility(
                visible = state.status == AgentStatus.AWAITING_CONFIRM && state.confirmRequest != null,
                enter = fadeIn(tween(180)),
                exit = fadeOut(tween(140))
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.padding(bottom = 12.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(palette.surface)
                            .border(1.dp, palette.border, RoundedCornerShape(10.dp))
                            .clickable { state.confirmRequest?.onDecision?.invoke(false) }
                            .padding(horizontal = 22.dp, vertical = 10.dp)
                    ) {
                        Text(
                            text = "Cancel",
                            style = MaterialTheme.typography.labelLarge,
                            color = palette.ink
                        )
                    }
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(palette.primaryBg)
                            .clickable { state.confirmRequest?.onDecision?.invoke(true) }
                            .padding(horizontal = 24.dp, vertical = 10.dp)
                    ) {
                        Text(
                            text = "Allow",
                            style = MaterialTheme.typography.labelLarge,
                            color = palette.primaryFg
                        )
                    }
                }
            }

            // Sculpted 3D animated companion orb centered cleanly
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 8.dp),
                contentAlignment = Alignment.Center
            ) {
                SmallRoundIconButton(
                    iconRes = R.drawable.ic_keyboard,
                    contentDescription = "Type",
                    active = showInput,
                    onClick = { showInput = !showInput },
                    modifier = Modifier.align(Alignment.CenterStart)
                )

                Box(
                    modifier = Modifier
                        .size(144.dp)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null
                        ) {
                            if (!permissions.allGranted && state.status == AgentStatus.IDLE && !permissions.microphone) {
                                onOpenPermissions()
                            } else {
                                onMicTap()
                            }
                        },
                    contentAlignment = Alignment.Center
                ) {
                    AndroidView(
                        factory = { ctx -> AgentCharacterView(ctx) },
                        update = { view ->
                            view.setAgentState(
                                status = state.status,
                                rmsLevel = state.rmsLevel,
                                isSpeaking = state.isSpeaking
                            )
                        },
                        modifier = Modifier.fillMaxSize()
                    )
                }

                if (messages.isNotEmpty()) {
                    Box(modifier = Modifier.align(Alignment.CenterEnd)) {
                        StatusPill(state = state, permissions = permissions)
                    }
                }
            }

            // Optional inline text command bar
            AnimatedVisibility(
                visible = showInput,
                enter = fadeIn(tween(160)),
                exit = fadeOut(tween(120))
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 14.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(palette.surface)
                        .border(1.dp, palette.border, RoundedCornerShape(14.dp))
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    BasicTextField(
                        value = typedCommand,
                        onValueChange = { typedCommand = it },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyLarge.copy(color = palette.ink),
                        cursorBrush = SolidColor(palette.ink),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(
                            onSend = {
                                if (typedCommand.isNotBlank()) {
                                    onRunCommand(typedCommand)
                                    typedCommand = ""
                                    showInput = false
                                }
                            }
                        ),
                        modifier = Modifier.weight(1f),
                        decorationBox = { inner ->
                            if (typedCommand.isEmpty()) {
                                Text(
                                    text = "Type command",
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = palette.muted
                                )
                            }
                            inner()
                        }
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .background(if (typedCommand.isNotBlank()) palette.primaryBg else palette.border)
                            .clickable(enabled = typedCommand.isNotBlank()) {
                                onRunCommand(typedCommand)
                                typedCommand = ""
                                showInput = false
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_arrow_upward),
                            contentDescription = "Run",
                            tint = if (typedCommand.isNotBlank()) palette.primaryFg else palette.muted,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(14.dp))
        }

        // Dimmed Scrim when Left Sidebar is open
        val scrimAlpha by animateFloatAsState(
            targetValue = if (drawerOpen) 0.42f else 0f,
            animationSpec = tween(220),
            label = "scrimAlpha"
        )
        if (drawerOpen || scrimAlpha > 0.01f) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .alpha(scrimAlpha)
                    .background(Color.Black)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) { drawerOpen = false }
            )
        }

        // Left Sidebar Drawer covering exactly 70% of screen width
        AnimatedVisibility(
            visible = drawerOpen,
            enter = slideInHorizontally(
                animationSpec = spring(dampingRatio = 0.86f, stiffness = Spring.StiffnessMediumLow),
                initialOffsetX = { -it }
            ),
            exit = slideOutHorizontally(
                animationSpec = tween(200),
                targetOffsetX = { -it }
            )
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth(0.70f)
                    .fillMaxHeight()
                    .background(palette.surface)
                    .border(1.dp, palette.border)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) { }
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .padding(horizontal = 18.dp, vertical = 14.dp)
            ) {
                // App Name Header inside Sidebar
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Image(
                        painter = painterResource(id = R.drawable.ic_brand_orb),
                        contentDescription = "MiDive",
                        modifier = Modifier
                            .size(32.dp)
                            .clip(RoundedCornerShape(9.dp))
                    )
                    Text(
                        text = assistantName.ifBlank { "MiDive" },
                        style = MaterialTheme.typography.titleLarge,
                        color = palette.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    if (sessions.isNotEmpty()) {
                        Icon(
                            painter = painterResource(R.drawable.ic_delete_outline),
                            contentDescription = "Clear all",
                            tint = palette.muted,
                            modifier = Modifier
                                .size(20.dp)
                                .clickable { pendingClearAll = true }
                        )
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                // New Chat Button
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(palette.primaryBg)
                        .clickable {
                            onNewSession()
                            drawerOpen = false
                        }
                        .padding(horizontal = 14.dp, vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_add),
                        contentDescription = null,
                        tint = palette.primaryFg,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = "New session",
                        style = MaterialTheme.typography.labelLarge,
                        color = palette.primaryFg
                    )
                }

                Spacer(modifier = Modifier.height(18.dp))

                Text(
                    text = "Sessions",
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.muted,
                    modifier = Modifier.padding(bottom = 8.dp)
                )

                // Sessions List
                if (sessions.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "No sessions",
                            style = MaterialTheme.typography.bodyMedium,
                            color = palette.muted
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        items(sessions, key = { it.id }) { session ->
                            val isActive = session.id == activeSession?.id
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (isActive) palette.canvas else Color.Transparent)
                                    .clickable {
                                        onOpenSession(session.id)
                                        drawerOpen = false
                                    }
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = session.title,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = palette.ink,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = formatSessionTime(session.updatedAtMs),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = palette.muted,
                                        maxLines = 1
                                    )
                                }
                                Icon(
                                    painter = painterResource(R.drawable.ic_delete_outline),
                                    contentDescription = "Delete",
                                    tint = palette.muted,
                                    modifier = Modifier
                                        .size(18.dp)
                                        .clickable { pendingDeleteSession = session }
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))
                HorizontalDivider(color = palette.border)
                Spacer(modifier = Modifier.height(10.dp))

                // Settings pinned cleanly at bottom of Sidebar
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .clickable {
                            drawerOpen = false
                            onOpenSettings()
                        }
                        .padding(horizontal = 12.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_settings),
                        contentDescription = null,
                        tint = palette.ink,
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = "Settings",
                        style = MaterialTheme.typography.titleMedium,
                        color = palette.ink,
                        modifier = Modifier.weight(1f)
                    )
                    if (!permissions.allGranted) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(palette.accentAmberFg)
                        )
                    }
                }
            }
        }

        // Delete single session confirmation dialog
        val delTarget = pendingDeleteSession
        if (delTarget != null) {
            AlertDialog(
                onDismissRequest = { pendingDeleteSession = null },
                containerColor = palette.surface,
                titleContentColor = palette.ink,
                textContentColor = palette.muted,
                title = { Text("Delete session?", style = MaterialTheme.typography.titleLarge) },
                text = { Text(delTarget.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                dismissButton = {
                    TextButton(onClick = { pendingDeleteSession = null }) {
                        Text("Cancel", color = palette.muted)
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            onDeleteSession(delTarget.id)
                            pendingDeleteSession = null
                        }
                    ) {
                        Text("Delete", color = palette.accentRedFg)
                    }
                }
            )
        }

        // Clear all sessions confirmation dialog
        if (pendingClearAll) {
            AlertDialog(
                onDismissRequest = { pendingClearAll = false },
                containerColor = palette.surface,
                titleContentColor = palette.ink,
                textContentColor = palette.muted,
                title = { Text("Clear all sessions?", style = MaterialTheme.typography.titleLarge) },
                text = { Text("All saved chats will be removed.") },
                dismissButton = {
                    TextButton(onClick = { pendingClearAll = false }) {
                        Text("Cancel", color = palette.muted)
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            onClearSessions()
                            pendingClearAll = false
                        }
                    ) {
                        Text("Delete", color = palette.accentRedFg)
                    }
                }
            )
        }
    }
}

@Composable
private fun StatusPill(
    state: AgentUiState,
    permissions: PermissionStatus
) {
    val palette = LocalMiDivePalette.current
    var dotCount by remember { mutableStateOf(1) }
    LaunchedEffect(state.status) {
        if (state.status == AgentStatus.THINKING) {
            while (true) {
                kotlinx.coroutines.delay(380L)
                dotCount = (dotCount % 3) + 1
            }
        } else {
            dotCount = 1
        }
    }

    val statusLabel = when {
        state.isSpeaking -> "Speaking"
        state.status == AgentStatus.IDLE -> if (permissions.allGranted) "Ready" else "Setup"
        state.status == AgentStatus.LISTENING -> "Listening"
        state.status == AgentStatus.THINKING -> "Thinking${".".repeat(dotCount)}"
        state.status == AgentStatus.ACTING -> state.lastActionLabel.ifBlank { "Working" }
        state.status == AgentStatus.AWAITING_CONFIRM -> "Confirm"
        state.status == AgentStatus.DONE -> "Done"
        state.status == AgentStatus.ERROR -> "Error"
        else -> "Ready"
    }

    val statusTint by animateColorAsState(
        targetValue = when {
            state.isSpeaking -> palette.accentBlueFg
            state.status == AgentStatus.LISTENING ||
                state.status == AgentStatus.THINKING ||
                state.status == AgentStatus.ACTING -> palette.accentBlueFg
            state.status == AgentStatus.AWAITING_CONFIRM -> palette.accentAmberFg
            state.status == AgentStatus.DONE -> palette.accentGreenFg
            state.status == AgentStatus.ERROR -> palette.accentRedFg
            else -> palette.muted
        },
        animationSpec = tween(200),
        label = "statusTint"
    )

    val statusBg by animateColorAsState(
        targetValue = when {
            state.isSpeaking -> palette.accentBlueBg
            state.status == AgentStatus.LISTENING ||
                state.status == AgentStatus.THINKING ||
                state.status == AgentStatus.ACTING -> palette.accentBlueBg
            state.status == AgentStatus.AWAITING_CONFIRM -> palette.accentAmberBg
            state.status == AgentStatus.DONE -> palette.accentGreenBg
            state.status == AgentStatus.ERROR -> palette.accentRedBg
            else -> palette.surface
        },
        animationSpec = tween(200),
        label = "statusBg"
    )

    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(statusBg)
            .border(
                width = 1.dp,
                color = if (state.status == AgentStatus.IDLE && !state.isSpeaking) {
                    palette.border
                } else {
                    statusTint.copy(alpha = 0.16f)
                },
                shape = RoundedCornerShape(999.dp)
            )
            .padding(horizontal = 12.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Text(
            text = statusLabel,
            style = MaterialTheme.typography.labelMedium,
            color = statusTint,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun SessionMessageBubble(msg: SessionMessage) {
    val palette = LocalMiDivePalette.current
    when (msg.role) {
        MessageRole.USER -> {
            Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                Box(
                    modifier = Modifier
                        .widthIn(max = 280.dp)
                        .clip(RoundedCornerShape(14.dp, 14.dp, 4.dp, 14.dp))
                        .background(palette.primaryBg)
                        .padding(horizontal = 14.dp, vertical = 10.dp)
                ) {
                    Text(
                        text = msg.text,
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.primaryFg
                    )
                }
            }
        }
        MessageRole.AGENT -> {
            Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
                Box(
                    modifier = Modifier
                        .widthIn(max = 280.dp)
                        .clip(RoundedCornerShape(14.dp, 14.dp, 14.dp, 4.dp))
                        .background(palette.surface)
                        .border(1.dp, palette.border, RoundedCornerShape(14.dp, 14.dp, 14.dp, 4.dp))
                        .padding(horizontal = 14.dp, vertical = 10.dp)
                ) {
                    Text(
                        text = msg.text,
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.ink
                    )
                }
            }
        }
        MessageRole.ACTION -> {
            Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(palette.surface)
                        .border(1.dp, palette.border, RoundedCornerShape(8.dp))
                        .padding(horizontal = 10.dp, vertical = 5.dp)
                ) {
                    Text(
                        text = msg.text,
                        style = MaterialTheme.typography.labelMedium,
                        color = palette.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
        MessageRole.CONFIRM -> {
            Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(palette.accentAmberBg)
                        .padding(horizontal = 12.dp, vertical = 7.dp)
                ) {
                    Text(
                        text = msg.text,
                        style = MaterialTheme.typography.labelMedium,
                        color = palette.accentAmberFg
                    )
                }
            }
        }
        MessageRole.ERROR -> {
            Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(palette.accentRedBg)
                        .padding(horizontal = 12.dp, vertical = 7.dp)
                ) {
                    Text(
                        text = msg.text,
                        style = MaterialTheme.typography.labelMedium,
                        color = palette.accentRedFg
                    )
                }
            }
        }
    }
}

@Composable
private fun TopIconButton(
    @DrawableRes iconRes: Int,
    contentDescription: String,
    showBadge: Boolean,
    onClick: () -> Unit
) {
    val palette = LocalMiDivePalette.current
    Box(
        modifier = Modifier.size(40.dp),
        contentAlignment = Alignment.Center
    ) {
        Surface(
            modifier = Modifier
                .size(40.dp)
                .clip(RoundedCornerShape(11.dp))
                .border(1.dp, palette.border, RoundedCornerShape(11.dp))
                .clickable(onClick = onClick),
            color = palette.surface
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    painter = painterResource(iconRes),
                    contentDescription = contentDescription,
                    tint = palette.ink,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
        if (showBadge) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(4.dp)
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(palette.accentAmberFg)
            )
        }
    }
}

@Composable
private fun SmallRoundIconButton(
    @DrawableRes iconRes: Int,
    contentDescription: String,
    active: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalMiDivePalette.current
    Box(
        modifier = modifier
            .size(42.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(if (active) palette.primaryBg else palette.surface)
            .border(1.dp, if (active) palette.primaryBg else palette.border, RoundedCornerShape(12.dp))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = contentDescription,
            tint = if (active) palette.primaryFg else palette.ink,
            modifier = Modifier.size(19.dp)
        )
    }
}

private fun formatSessionTime(ts: Long): String {
    val sdf = SimpleDateFormat("MMM d, HH:mm", Locale.getDefault())
    return sdf.format(Date(ts))
}
