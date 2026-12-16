package dev.tasty.android.ui.remote

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.unit.dp
import dev.tasty.android.ui.TastyTokens as T

/**
 * Git of the profile [profileId] at [path], in a popup over the area it is placed in: a scrim with
 * the [GitPage] in a panel that leaves the popup margin around it. Tapping the scrim closes it
 * ([onClose]), as Back does. The settings check the page asks for shows over the page in the same
 * panel, and closing it shows the page as it was.
 */
@Composable
fun GitPopup(
    profileId: String,
    path: String,
    onClose: () -> Unit,
    onOpenExplorer: (folder: String) -> Unit,
    onSetShell: () -> Unit,
    onGoToRemote: () -> Unit,
) {
    var checking by rememberSaveable { mutableStateOf(false) }
    var command by rememberSaveable { mutableStateOf<String?>(null) }
    val shape = RoundedCornerShape(T.radius)
    Box(
        Modifier
            .fillMaxSize()
            .background(T.scrimBg)
            .clickable(interactionSource = null, indication = null, onClick = onClose)
            .padding(T.androidPopupMargin),
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .shadow(16.dp, shape)
                .background(T.bgPanel, shape)
                .border(T.borderWidth, T.borderFrame, shape)
                .padding(T.borderWidth)
                .clip(shape),
        ) {
            GitPage(profileId, path, onClose, onOpenExplorer, onSetShell, onGoToRemote) { sent ->
                command = sent
                checking = true
            }
            if (checking) InspectPage(profileId, onBack = { checking = false }, command = command)
        }
    }
}
