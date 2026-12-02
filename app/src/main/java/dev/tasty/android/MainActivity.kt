package dev.tasty.android

import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import dev.tasty.android.net.AndroidLocalNetworkPermission
import dev.tasty.android.net.LocalNetworkRequester
import dev.tasty.android.ui.theme.TastyTheme
import dev.tasty.android.workspace.WorkspaceScreen

/**
 * The one activity. While it is started it is the screen of the local network permission
 * request: it attaches it in [onStart] and detaches it in [onStop], so a request never waits on a
 * screen the user cannot see.
 *
 * The permission request carries the gate's generation. The generation of the request on screen is
 * kept across a recreation of the activity (`savedInstanceState`), and the system hands the
 * result to the new activity's launcher, which gives it back with that generation; the gate ends
 * only the waits of that generation, and a late one only updates the permission state.
 */
class MainActivity : ComponentActivity() {
    // The generation of the request on screen, or NO_REQUEST.
    private var requested = NO_REQUEST

    private val permission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val generation = requested
            requested = NO_REQUEST
            if (generation != NO_REQUEST) AppNet.of(this).gate.onRequestResult(generation, granted)
        }

    private val requester =
        LocalNetworkRequester { generation ->
            requested = generation
            permission.launch(AndroidLocalNetworkPermission.NAME)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requested = savedInstanceState?.getLong(REQUESTED, NO_REQUEST) ?: NO_REQUEST
        // The app is always dark, so the system bars draw light icons whatever the system theme.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        setContent {
            TastyTheme(darkTheme = true) {
                WorkspaceScreen()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        val net = AppNet.of(this)
        // The app signals start with the process; when that failed, each start tries again.
        net.hub.restart()
        net.gate.attach(requester)
    }

    override fun onStop() {
        val net = AppNet.of(this)
        net.gate.detach(requester)
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLong(REQUESTED, requested)
    }

    private companion object {
        const val REQUESTED = "dev.tasty.android.localNetworkRequest"
        const val NO_REQUEST = -1L
    }
}
