package dev.behradhz.meowzix.feature.telegramauth

import androidx.activity.compose.BackHandler
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.google.i18n.phonenumbers.PhoneNumberUtil
import java.util.Locale
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import dev.behradhz.meowzix.navigation.dockAwareBottomPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.Email
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Logout
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Phone
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.behradhz.meowzix.domain.telegram.TelegramAuthState
import dev.behradhz.meowzix.domain.telegram.TelegramAuthStep
import dev.behradhz.meowzix.domain.telegram.TelegramMusicSourceMode
import dev.behradhz.meowzix.domain.telegram.TelegramMusicSourceState
import dev.behradhz.meowzix.domain.telegram.TelegramConnectionStatus
import dev.behradhz.meowzix.ui.components.GlassSurface
import dev.behradhz.meowzix.ui.components.MeowzixStickyHeader
import dev.behradhz.meowzix.feature.library.PlaylistGlassBackdrop
import dev.behradhz.meowzix.feature.library.PlaylistGlassPanel
import dev.behradhz.meowzix.ui.components.MeowzixHeaderAction
import dev.behradhz.meowzix.ui.components.TelegramGlassChrome
import dev.behradhz.meowzix.ui.components.TelegramGlassInput
import dev.chrisbanes.haze.hazeSource

@Composable
fun TelegramAuthRoute(
    onBack: () -> Unit,
    viewModel: TelegramAuthViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val musicSourceState by viewModel.musicSourceState.collectAsStateWithLifecycle()
    LifecycleResumeEffect(viewModel) {
        viewModel.setAuthScreenActive(true)
        onPauseOrDispose { viewModel.setAuthScreenActive(false) }
    }
    TelegramAuthScreen(
            state = state,
            musicSourceState = musicSourceState,
            onBack = onBack,
            onPhoneNumber = viewModel::submitPhoneNumber,
            onCode = viewModel::submitCode,
            onPassword = viewModel::submitPassword,
            onEmailAddress = viewModel::submitEmailAddress,
            onEmailCode = viewModel::submitEmailCode,
            onRegister = viewModel::register,
            onLogout = viewModel::logout,
            onClearError = viewModel::clearError,
            onRefreshSources = viewModel::refreshMusicSources,
            onSearchSources = viewModel::searchMusicSources,
            onSetSourceMode = viewModel::setMusicSourceMode,
            onSyncSources = viewModel::syncSelectedSources,
            onClearMusicSourceError = viewModel::clearMusicSourceError,
    )
}

@Composable
private fun TelegramAuthScreen(
    state: TelegramAuthState,
    musicSourceState: TelegramMusicSourceState,
    onBack: () -> Unit,
    onPhoneNumber: (String) -> Unit,
    onCode: (String) -> Unit,
    onPassword: (String) -> Unit,
    onEmailAddress: (String) -> Unit,
    onEmailCode: (String) -> Unit,
    onRegister: (String, String) -> Unit,
    onLogout: () -> Unit,
    onClearError: () -> Unit,
    onRefreshSources: () -> Unit,
    onSearchSources: (String) -> kotlinx.coroutines.flow.Flow<dev.behradhz.meowzix.domain.telegram.TelegramChatSearchPage>,
    onSetSourceMode: (Long, TelegramMusicSourceMode) -> Unit,
    onSyncSources: () -> Unit,
    onClearMusicSourceError: () -> Unit,
) {
    var region by rememberSaveable {
        mutableStateOf(Locale.getDefault().country.takeIf { it.length == 2 } ?: "IR")
    }
    var nationalNumber by rememberSaveable { mutableStateOf("") }
    var pendingPhone by rememberSaveable { mutableStateOf("") }
    val history = remember { mutableStateListOf<TelegramAuthStep>() }
    var previouslySeen by remember { mutableStateOf<TelegramAuthStep?>(null) }
    var historyPosition by remember { mutableIntStateOf(-1) }
    var restartingChallenge by remember { mutableStateOf(false) }

    LaunchedEffect(state.step) {
        val current = state.step
        if (current is TelegramAuthStep.WaitPhoneNumber || current is TelegramAuthStep.Ready) {
            history.clear()
        } else if (restartingChallenge) {
            history.clear()
            history.add(TelegramAuthStep.WaitPhoneNumber)
            restartingChallenge = false
        } else if (previouslySeen != current) {
            if (history.isEmpty() && current !is TelegramAuthStep.Initializing &&
                current !is TelegramAuthStep.ConfigurationRequired
            ) history.add(TelegramAuthStep.WaitPhoneNumber)
            val prior = previouslySeen
            if (prior != null && prior !is TelegramAuthStep.Initializing &&
                prior !is TelegramAuthStep.WaitPhoneNumber &&
                prior !is TelegramAuthStep.ConfigurationRequired &&
                prior !is TelegramAuthStep.Closed &&
                prior !is TelegramAuthStep.Closing &&
                prior !is TelegramAuthStep.Ready &&
                prior != current && history.lastOrNull() != prior
            ) history.add(prior)
        }
        if (current is TelegramAuthStep.WaitCode) {
            pendingPhone = current.phoneNumber
            if (nationalNumber.isBlank()) {
                runCatching {
                    val util = PhoneNumberUtil.getInstance()
                    val parsed = util.parse(current.phoneNumber, "ZZ")
                    val resolved = util.getRegionCodeForNumber(parsed)
                        ?: util.getRegionCodeForCountryCode(parsed.countryCode)
                    if (resolved.length == 2) region = resolved
                    nationalNumber = util.getNationalSignificantNumber(parsed)
                }
            }
        }
        previouslySeen = current
        historyPosition = -1
    }

    val replaying = historyPosition in history.indices
    val displayedStep = if (replaying) history[historyPosition] else state.step
    val backAction: () -> Unit = {
        val previous = if (state.step is TelegramAuthStep.Ready) null
            else telegramPreviousStepIndex(historyPosition, history.size)
        if (previous == null) onBack() else historyPosition = previous
    }
    BackHandler { backAction() }

    PlaylistGlassBackdrop(variation = 2) { hazeState ->
        val keyboardVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
        Box(Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier.fillMaxSize()
                    .hazeSource(hazeState)
                    .imePadding()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 18.dp)
                    .padding(top = 110.dp, bottom = if (keyboardVisible) 24.dp else dockAwareBottomPadding(176.dp)),
                verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(14.dp),
            ) {
        state.errorMessage?.let { message ->
            Spacer(Modifier.height(10.dp))
            GlassSurface(
                hazeState = hazeState,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(24.dp),
                fallbackColor = MaterialTheme.colorScheme.error.copy(alpha = 0.22f),
                tint = MaterialTheme.colorScheme.error.copy(alpha = 0.08f),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.ErrorOutline, contentDescription = null,
                            tint = MaterialTheme.colorScheme.error)
                        Text("Telegram needs attention",
                            modifier = Modifier.padding(start = 10.dp),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold)
                    }
                    Text(message, style = MaterialTheme.typography.bodyMedium)
                    Row(modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = androidx.compose.foundation.layout.Arrangement.End) {
                        TextButton(onClick = onClearError) { Text("Dismiss") }
                    }
                }
            }
        }

        Spacer(Modifier.height(14.dp))

        PlaylistGlassPanel(
            hazeState = hazeState,
            modifier = Modifier.fillMaxWidth(),
            radius = 26.dp,
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 22.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (replaying && displayedStep !is TelegramAuthStep.WaitPhoneNumber) {
                    PreviousTelegramStep(
                        step = displayedStep,
                        canRequestCode = displayedStep is TelegramAuthStep.WaitCode && pendingPhone.isNotBlank(),
                        onRestart = {
                            if (displayedStep is TelegramAuthStep.WaitCode && pendingPhone.isNotBlank()) {
                                restartingChallenge = true
                                historyPosition = -1
                                onPhoneNumber(pendingPhone)
                            } else {
                                historyPosition = 0
                            }
                        },
                        onReturnToCurrent = { historyPosition = -1 },
                    )
                } else when (val step = displayedStep) {
                    TelegramAuthStep.Initializing -> ProgressState("Connecting to Telegram…")
                    TelegramAuthStep.ConfigurationRequired -> MessageState(
                        icon = { Icon(Icons.Rounded.Settings, contentDescription = null) },
                        title = "Telegram setup required",
                        message = "This development build needs its Telegram API configuration before sign-in can start.",
                    )
                    TelegramAuthStep.WaitPhoneNumber -> TelegramPhoneEntry(
                        region = region,
                        onRegionChange = { region = it },
                        nationalNumber = nationalNumber,
                        onNationalNumberChange = { nationalNumber = it },
                        enabled = !state.isSubmitting,
                        onSubmit = { phone ->
                            pendingPhone = phone
                            if (replaying) {
                                restartingChallenge = true
                                historyPosition = -1
                            }
                            onPhoneNumber(phone)
                        },
                    )
                    is TelegramAuthStep.WaitCode -> SingleValueForm(
                        icon = { Icon(Icons.Rounded.Lock, contentDescription = null) },
                        title = "Authentication code",
                        guidance = "Enter the code Telegram sent for ${step.phoneNumber}.",
                        label = "Code",
                        submitLabel = "Verify",
                        enabled = !state.isSubmitting,
                        keyboardType = KeyboardType.Number,
                        onSubmit = onCode,
                    )
                    is TelegramAuthStep.WaitPassword -> SingleValueForm(
                        icon = { Icon(Icons.Rounded.Lock, contentDescription = null) },
                        title = "Two-step verification",
                        guidance = buildString {
                            append("Enter your Telegram password.")
                            if (step.hint.isNotBlank()) append(" Hint: ${step.hint}")
                        },
                        label = "Password",
                        submitLabel = "Verify",
                        enabled = !state.isSubmitting,
                        isPassword = true,
                        onSubmit = onPassword,
                    )
                    TelegramAuthStep.WaitEmailAddress -> SingleValueForm(
                        icon = { Icon(Icons.Rounded.Email, contentDescription = null) },
                        title = "Email confirmation",
                        guidance = "Telegram requires an email address for this sign-in.",
                        label = "Email address",
                        submitLabel = "Continue",
                        enabled = !state.isSubmitting,
                        keyboardType = KeyboardType.Email,
                        onSubmit = onEmailAddress,
                    )
                    is TelegramAuthStep.WaitEmailCode -> SingleValueForm(
                        icon = { Icon(Icons.Rounded.Email, contentDescription = null) },
                        title = "Email code",
                        guidance = "Enter the ${step.codeLength}-character code sent to ${step.emailPattern}.",
                        label = "Email code",
                        submitLabel = "Verify",
                        enabled = !state.isSubmitting,
                        onSubmit = onEmailCode,
                    )
                    TelegramAuthStep.WaitRegistration -> RegistrationForm(
                        enabled = !state.isSubmitting,
                        onSubmit = onRegister,
                    )
                    is TelegramAuthStep.WaitOtherDeviceConfirmation -> OtherDeviceConfirmation(step.link)
                    TelegramAuthStep.Ready -> ReadyState(
                        musicSourceState = musicSourceState,
                        enabled = !state.isSubmitting,
                        onRefreshSources = onRefreshSources,
                        onSearchSources = onSearchSources,
                        onSetSourceMode = onSetSourceMode,
                        onSyncSources = onSyncSources,
                        onClearMusicSourceError = onClearMusicSourceError,
                        onLogout = onLogout,
                    )
                    TelegramAuthStep.LoggingOut -> ProgressState("Logging out…")
                    TelegramAuthStep.Closing -> ProgressState("Reconnecting to Telegram…")
                    TelegramAuthStep.Closed -> ProgressState("Restoring Telegram session…")
                    is TelegramAuthStep.Unsupported -> MessageState(
                        icon = { Icon(Icons.Rounded.ErrorOutline, contentDescription = null) },
                        title = "Telegram needs attention",
                        message = step.reason,
                    )
                }

                if (state.isSubmitting && state.step !is TelegramAuthStep.Initializing) {
                    CircularProgressIndicator(
                        modifier = Modifier.padding(top = 20.dp),
                        strokeWidth = 3.dp,
                    )
                }
            }
        }

            }
            MeowzixStickyHeader(
                showProxyAction = true,
                title = if (state.step is TelegramAuthStep.Ready) "Telegram chats" else "Telegram",
                subtitle = if (state.step is TelegramAuthStep.Ready)
                    "${musicSourceState.selectedChatIds.size} selected sources"
                else telegramConnectionLabel(state.connectionStatus),
                hazeState = hazeState,
                modifier = Modifier.align(Alignment.TopCenter),
                leadingActions = {
                    MeowzixHeaderAction("Back", Icons.AutoMirrored.Rounded.ArrowBack, backAction)
                },
            )
        }
    }
}

@Composable
private fun PreviousTelegramStep(
    step: TelegramAuthStep,
    canRequestCode: Boolean,
    onRestart: () -> Unit,
    onReturnToCurrent: () -> Unit,
) {
    MessageState(
        icon = { Icon(Icons.Rounded.Lock, contentDescription = null) },
        title = when (step) {
            is TelegramAuthStep.WaitCode -> "Authentication code"
            is TelegramAuthStep.WaitEmailAddress -> "Email address"
            is TelegramAuthStep.WaitEmailCode -> "Email code"
            is TelegramAuthStep.WaitPassword -> "Two-step verification"
            is TelegramAuthStep.WaitRegistration -> "Registration"
            else -> "Previous sign-in step"
        },
        message = if (canRequestCode) {
            "Telegram has already moved beyond this code. Request a fresh code to verify again."
        } else {
            "Telegram has already completed this step. To change it, restart sign-in from your phone number."
        },
    )
    Button(
        onClick = onRestart,
        shape = RoundedCornerShape(22.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(if (canRequestCode) "Request a new code" else "Edit phone number")
    }
    TextButton(onClick = onReturnToCurrent) {
        Text("Return to current step")
    }
}

@Composable
private fun SingleValueForm(
    icon: @Composable () -> Unit,
    title: String,
    guidance: String,
    label: String,
    submitLabel: String,
    enabled: Boolean,
    keyboardType: KeyboardType = KeyboardType.Text,
    isPassword: Boolean = false,
    onSubmit: (String) -> Unit,
) {
    var value by remember(title) { mutableStateOf("") }
    MessageState(icon = icon, title = title, message = guidance)
    TelegramGlassInput(
        value = value, onValueChange = { value = it },
        label = label, enabled = enabled, keyboardType = keyboardType,
        password = isPassword, modifier = Modifier.fillMaxWidth(),
    )
    Button(
        onClick = {
            onSubmit(value)
        },
        enabled = enabled && value.isNotBlank(),
        shape = RoundedCornerShape(22.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 14.dp),
    ) {
        Text(submitLabel, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun RegistrationForm(enabled: Boolean, onSubmit: (String, String) -> Unit) {
    var firstName by remember { mutableStateOf("") }
    var lastName by remember { mutableStateOf("") }
    MessageState(
        icon = { Icon(Icons.Rounded.Person, contentDescription = null) },
        title = "Create Telegram profile",
        message = "Telegram needs a profile name to finish account registration.",
    )
    TelegramGlassInput(firstName, { firstName = it }, "First name", Modifier.fillMaxWidth(), enabled)
    Spacer(Modifier.height(10.dp))
    TelegramGlassInput(lastName, { lastName = it }, "Last name", Modifier.fillMaxWidth(), enabled)
    Button(
        onClick = {
            val first = firstName
            val last = lastName
            firstName = ""
            lastName = ""
            onSubmit(first, last)
        },
        enabled = enabled && firstName.isNotBlank(),
        shape = RoundedCornerShape(22.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 16.dp),
    ) {
        Text("Register", fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun OtherDeviceConfirmation(link: String) {
    val uriHandler = LocalUriHandler.current
    MessageState(
        icon = { Icon(Icons.Rounded.OpenInNew, contentDescription = null) },
        title = "Confirm on another device",
        message = "Telegram requires approval from a device where you're already signed in.",
    )
    Button(
        onClick = { uriHandler.openUri(link) },
        shape = RoundedCornerShape(22.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text("Open confirmation", fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun ReadyState(
    musicSourceState: TelegramMusicSourceState,
    enabled: Boolean,
    onRefreshSources: () -> Unit,
    onSearchSources: (String) -> kotlinx.coroutines.flow.Flow<dev.behradhz.meowzix.domain.telegram.TelegramChatSearchPage>,
    onSetSourceMode: (Long, TelegramMusicSourceMode) -> Unit,
    onSyncSources: () -> Unit,
    onClearMusicSourceError: () -> Unit,
    onLogout: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth()
            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.09f), RoundedCornerShape(18.dp))
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Rounded.CheckCircle, contentDescription = null,
            tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(22.dp))
        Column(Modifier.padding(start = 12.dp)) {
            Text("Telegram connected", style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold)
            Text("Choose where each chat's music appears.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    Spacer(Modifier.height(18.dp))
    TelegramMusicSourcePicker(
        state = musicSourceState,
        enabled = enabled,
        onRefresh = onRefreshSources,
        onSearch = onSearchSources,
        onSetMode = onSetSourceMode,
        onSync = onSyncSources,
        onClearError = onClearMusicSourceError,
    )
    OutlinedButton(
        onClick = onLogout,
        enabled = enabled && !musicSourceState.isSyncing,
        shape = RoundedCornerShape(22.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 10.dp),
    ) {
        Icon(Icons.Rounded.Logout, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.size(8.dp))
        Text("Log out")
    }
}

@Composable
internal fun MessageState(
    icon: @Composable () -> Unit,
    title: String,
    message: String,
) {
    Surface(
        modifier = Modifier.size(52.dp),
        shape = CircleShape,
        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f),
        contentColor = MaterialTheme.colorScheme.primary,
    ) {
        Box(contentAlignment = Alignment.Center) { icon() }
    }
    Text(
        text = title,
        style = MaterialTheme.typography.titleLarge,
        fontWeight = FontWeight.Bold,
        textAlign = TextAlign.Center,
        modifier = Modifier.padding(top = 18.dp),
    )
    Text(
        text = message,
        style = MaterialTheme.typography.bodyLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        modifier = Modifier.padding(top = 8.dp, bottom = 20.dp),
    )
}

@Composable
private fun ProgressState(message: String) {
    CircularProgressIndicator(strokeWidth = 3.dp)
    Spacer(Modifier.height(18.dp))
    Text(
        text = message,
        textAlign = TextAlign.Center,
        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.68f),
    )
}

private fun telegramConnectionLabel(status: TelegramConnectionStatus): String = when (status) {
    TelegramConnectionStatus.STARTING -> "Starting"
    TelegramConnectionStatus.WAITING_FOR_NETWORK -> "Waiting for network"
    TelegramConnectionStatus.CONNECTING_TO_PROXY -> "Connecting to proxy"
    TelegramConnectionStatus.CONNECTING -> "Connecting"
    TelegramConnectionStatus.UPDATING -> "Updating connection"
    TelegramConnectionStatus.CONNECTED -> "Connected"
}
