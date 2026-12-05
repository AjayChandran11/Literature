package com.cards.game.literature.ui.lobby

import com.cards.game.literature.ui.common.errorMessages
import androidx.compose.animation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.cards.game.literature.preferences.TutorialPrefs
import com.cards.game.literature.network.NetworkMonitor
import com.cards.game.literature.notifications.RequestNotificationPermissionOnce
import com.cards.game.literature.ui.home.GameSetupDialog
import com.cards.game.literature.viewmodel.LoadingOperation
import com.cards.game.literature.viewmodel.LobbyViewModel
import literature.composeapp.generated.resources.Res
import literature.composeapp.generated.resources.*
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.viewmodel.koinViewModel
import com.cards.game.literature.repository.FatalSessionError

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LobbyScreen(
    playerName: String,
    onNavigateToWaitingRoom: (roomCode: String) -> Unit,
    onBack: () -> Unit,
    initialRoomCode: String? = null,
    viewModel: LobbyViewModel = koinViewModel()
) {
    val uiState by viewModel.uiState.collectAsState()
    val isNetworkAvailable by NetworkMonitor.isNetworkAvailable.collectAsState()
    var showCreateDialog by remember { mutableStateOf(false) }
    var createPublic by rememberSaveable { mutableStateOf(false) }
    // Prefill the code from a deep-link invite so it stays visible if the auto-join fails.
    var joinRoomCode by remember { mutableStateOf(initialRoomCode.orEmpty()) }
    val snackbarHostState = remember { SnackbarHostState() }

    RequestNotificationPermissionOnce()

    // Auto-join when arriving via an invite link. joinRoom() waits for the server warm-up
    // internally, so it's safe to fire immediately; the Join button shows its spinner.
    LaunchedEffect(Unit) {
        if (!initialRoomCode.isNullOrBlank() && playerName.isNotBlank()) {
            viewModel.joinRoom(initialRoomCode, playerName, source = "invite")
        }
    }

    LaunchedEffect(Unit) {
        viewModel.navigateToWaitingRoom.collect { roomCode ->
            onNavigateToWaitingRoom(roomCode)
        }
    }

    val errorMessages = errorMessages()
    val errorText = uiState.errorMessage?.let { errorMessages.of(it) }
    LaunchedEffect(errorText) {
        errorText?.let {
            snackbarHostState.showSnackbar(it, duration = SnackbarDuration.Short)
            viewModel.clearError()
        }
    }
    val admissionTimeoutMsg = stringResource(Res.string.lobby_error_admission_timeout)
    LaunchedEffect(uiState.admissionTimedOut) {
        if (uiState.admissionTimedOut) {
            snackbarHostState.showSnackbar(admissionTimeoutMsg, duration = SnackbarDuration.Short)
            viewModel.clearError()
        }
    }

    val roomGoneMsg = stringResource(Res.string.error_room_gone)
    val seatLostMsg = stringResource(Res.string.error_seat_lost)
    val updateRequiredMsg = stringResource(Res.string.error_update_required)
    LaunchedEffect(uiState.fatalError) {
        uiState.fatalError?.let { fatal ->
            val message = when (fatal) {
                FatalSessionError.ROOM_GONE -> roomGoneMsg
                FatalSessionError.SEAT_LOST -> seatLostMsg
                FatalSessionError.UPDATE_REQUIRED -> updateRequiredMsg
            }
            snackbarHostState.showSnackbar(message, duration = SnackbarDuration.Long)
            viewModel.clearFatalError()
        }
    }

    Scaffold(
        snackbarHost = {
            SnackbarHost(snackbarHostState) { data ->
                Snackbar(
                    snackbarData = data,
                    containerColor = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    shape = RoundedCornerShape(12.dp)
                )
            }
        }
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(paddingValues)
                .padding(32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Text(
                text = stringResource(Res.string.home_play_online),
                style = MaterialTheme.typography.headlineLarge,
                color = MaterialTheme.colorScheme.secondary
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = stringResource(Res.string.lobby_playing_as, playerName),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(48.dp))

            if (!isNetworkAvailable) {
                // The buttons below are disabled while offline; say why instead of looking broken.
                Text(
                    text = stringResource(Res.string.lobby_offline_notice),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(0.8f)
                )
                Spacer(modifier = Modifier.height(16.dp))
            }

            // Quick Play: a table in seconds, every time. The server seats you at a public table
            // that has not dealt yet or opens one that deals itself shortly; never a running game.
            Button(
                onClick = { TutorialPrefs.markQuickPlayTried(); viewModel.quickPlay(playerName) },
                modifier = Modifier
                    .fillMaxWidth(0.8f)
                    .height(56.dp),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
                enabled = !uiState.isLoading && isNetworkAvailable
            ) {
                if (uiState.loadingOperation == LoadingOperation.QUICK_PLAY) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(24.dp),
                        color = MaterialTheme.colorScheme.onPrimary,
                        strokeWidth = 2.5.dp
                    )
                } else {
                    Icon(Icons.Filled.Bolt, contentDescription = null, modifier = Modifier.size(24.dp))
                    // The bolt glyph carries ~6dp of empty box on each side, so 2dp here reads as the usual 8dp.
                    Spacer(modifier = Modifier.width(2.dp))
                    Text(
                        text = stringResource(Res.string.lobby_quick_play),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
            Spacer(modifier = Modifier.height(20.dp))

            // Create Room (with friends): tonal now that Quick Play is the primary action.
            FilledTonalButton(
                onClick = { showCreateDialog = true },
                modifier = Modifier
                    .fillMaxWidth(0.8f)
                    .height(56.dp),
                shape = RoundedCornerShape(12.dp),
                enabled = !uiState.isLoading && isNetworkAvailable
            ) {
                if (uiState.loadingOperation == LoadingOperation.CREATE) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(24.dp),
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        strokeWidth = 2.5.dp
                    )
                } else {
                    Text(
                        stringResource(Res.string.lobby_create_room),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold
                    )
                }
            }

            Spacer(modifier = Modifier.height(24.dp))

            // Join Room
            Text(
                text = stringResource(Res.string.lobby_join_with_code),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(12.dp))

            OutlinedTextField(
                value = joinRoomCode,
                onValueChange = { joinRoomCode = it.uppercase().take(6) },
                label = { Text(stringResource(Res.string.lobby_room_code_hint)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(0.8f),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = MaterialTheme.colorScheme.secondary,
                    focusedLabelColor = MaterialTheme.colorScheme.secondary,
                    cursorColor = MaterialTheme.colorScheme.secondary
                )
            )

            Spacer(modifier = Modifier.height(16.dp))

            Button(
                onClick = { viewModel.joinRoom(joinRoomCode, playerName) },
                enabled = joinRoomCode.length == 6 && !uiState.isLoading && isNetworkAvailable,
                modifier = Modifier
                    .fillMaxWidth(0.8f)
                    .height(56.dp),
                shape = RoundedCornerShape(12.dp)
            ) {
                if (uiState.loadingOperation == LoadingOperation.JOIN) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(24.dp),
                        color = MaterialTheme.colorScheme.onPrimary,
                        strokeWidth = 2.5.dp
                    )
                } else {
                    Text(
                        stringResource(Res.string.lobby_join_room),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold
                    )
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            TextButton(onClick = onBack) {
                Text(stringResource(Res.string.button_back), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }

            AnimatedVisibility(
                visible = uiState.showWarmingUp,
                enter = fadeIn() + expandVertically(expandFrom = Alignment.Top),
                exit = fadeOut() + shrinkVertically(shrinkTowards = Alignment.Top)
            ) {
                Text(
                    text = stringResource(Res.string.lobby_server_warming_up),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(top = 16.dp)
                )
            }
        }
    }

    if (showCreateDialog) {
        GameSetupDialog(
            onDismiss = { showCreateDialog = false },
            onConfirm = { playerCount, _ ->
                showCreateDialog = false
                viewModel.createRoom(playerName, playerCount, createPublic)
            },
            confirmLabel = stringResource(Res.string.lobby_create_room),
            allowEightPlayers = true,
            showDifficulty = false,
            extraContent = { PublicTableSwitch(checked = createPublic, onChecked = { createPublic = it }) }
        )
    }
}

/** Lets Quick Play seat strangers at this room while it waits to deal. Off by default: a room made from here is usually for friends. */
@Composable
private fun PublicTableSwitch(checked: Boolean, onChecked: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(Res.string.create_room_public_title),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = stringResource(Res.string.create_room_public_subtitle),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(checked = checked, onCheckedChange = onChecked)
    }
}
