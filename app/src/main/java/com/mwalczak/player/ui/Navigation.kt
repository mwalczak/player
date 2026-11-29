package com.mwalczak.player.ui

import java.util.Date
import java.text.DateFormat
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import androidx.compose.material3.AlertDialog
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.filterNotNull
import com.mwalczak.player.data.CatalogState
import com.mwalczak.player.data.reminders.Reminder
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import android.content.Context
import android.widget.Toast
import com.mwalczak.player.cast.RemoteCommand
import com.mwalczak.player.cast.RemoteStatus
import com.mwalczak.player.cast.isPlaying
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.mwalczak.player.AppContainer
import com.mwalczak.player.PlaybackQueue
import com.mwalczak.player.data.Channel
import com.mwalczak.player.ui.home.CategoryScreen
import com.mwalczak.player.ui.home.HomeScreen
import com.mwalczak.player.ui.lists.ChannelPickerScreen
import com.mwalczak.player.ui.lists.ListDetailScreen
import com.mwalczak.player.ui.login.LoginScreen
import com.mwalczak.player.ui.player.PlayerScreen
import kotlinx.coroutines.launch

object Routes {
    const val LOGIN = "login"
    const val ADD_PROFILE = "add-profile"
    const val HOME = "home"
    const val CATEGORY = "category/{id}"
    const val LIST = "list/{id}"
    const val PICKER = "picker/{id}"
    const val PLAYER = "player"
    const val RECORDING = "recording/{id}"
    /** A phone's recording played on this TV. */
    const val REMOTE_RECORDING = "recording-remote"

    fun category(id: String) = "category/${android.net.Uri.encode(id)}"
    fun list(id: String) = "list/$id"
    fun picker(id: String) = "picker/$id"
    fun recording(id: String) = "recording/${android.net.Uri.encode(id)}"
}

/** Callbacks shared by every screen that shows channels. */
class Actions(
    private val nav: NavHostController,
    private val container: AppContainer,
    private val context: Context,
) {
    /** Plays locally, or on the TV when one is selected with the cast button. */
    fun play(title: String, channels: List<Channel>, index: Int, autoplay: Boolean = false) {
        if (channels.isEmpty()) return
        val queue = PlaybackQueue(title, channels, index.coerceIn(channels.indices), autoplay = autoplay)
        val target = container.remote.target.value
        if (target != null) {
            // The phone's recording has the account's only stream: the TV would cut it off.
            if (container.recordings.blocksWatching.value) {
                Toast.makeText(context, "Recording – ${target.name} can play when it ends (one stream on your account)", Toast.LENGTH_LONG).show()
                return
            }
            container.appScope.launch {
                container.remote.play(target, queue)
                    .onSuccess { Toast.makeText(context, "▶ ${it.playing} on ${target.name}", Toast.LENGTH_SHORT).show() }
                    .onFailure { Toast.makeText(context, "${target.name}: ${it.message}", Toast.LENGTH_LONG).show() }
            }
            return
        }
        playLocally(queue)
    }

    /**
     * Autoplay through [channels], starting from the channel being watched: the one on the TV
     * when casting, otherwise the one watched last here (the top of the list if neither is in it).
     */
    fun autoplay(title: String, channels: List<Channel>) {
        val start = autoplayStart(channels, container.remote.targetStatus.value, container.library.library.value.recent)
        play(title, channels, start, autoplay = true)
    }

    fun playLocally(queue: PlaybackQueue) {
        // A TV that was just signed in by the phone may still show the login screen.
        if (nav.currentDestination?.route == Routes.LOGIN) nav.navigate(Routes.HOME) { popUpTo(0) }
        container.pendingQueue = queue
        // Replace a player that is already open (e.g. when the phone switches channel on the TV),
        // otherwise keep the back stack so Back returns to the list the channel came from.
        if (nav.currentDestination?.route == Routes.PLAYER) {
            nav.navigate(Routes.PLAYER) { popUpTo(Routes.PLAYER) { inclusive = true } }
        } else {
            nav.navigate(Routes.PLAYER)
        }
    }

    fun openCategory(id: String) = nav.navigate(Routes.category(id))
    fun openList(id: String) = nav.navigate(Routes.list(id))
    fun openPicker(listId: String) = nav.navigate(Routes.picker(listId))

    /**
     * Plays a recording; on the TV instead when one is selected with the cast button. From the
     * live player (waiting for that recording) it takes its place.
     */
    fun openRecording(id: String) {
        val target = container.remote.target.value
        if (target != null) {
            val recording = container.recordings.get(id) ?: return
            container.appScope.launch {
                container.castRecording(target, id, recording.positionMs)
                    .onSuccess { Toast.makeText(context, "▶ ${recording.title} on ${target.name}", Toast.LENGTH_SHORT).show() }
                    .onFailure { Toast.makeText(context, "${target.name}: ${it.message}", Toast.LENGTH_LONG).show() }
            }
            return
        }
        if (nav.currentDestination?.route == Routes.PLAYER) {
            nav.navigate(Routes.recording(id)) { popUpTo(Routes.PLAYER) { inclusive = true } }
        } else {
            nav.navigate(Routes.recording(id))
        }
    }
    fun back() = nav.popBackStack()

    /** Leaves a list or category for the Home page, not the tab it was opened from. */
    fun backHome() {
        returnHome = true
        nav.popBackStack()
    }

    private var returnHome = false

    /** True once after [backHome]: the home screen then shows Home. */
    fun takeReturnHome(): Boolean = returnHome.also { returnHome = false }

    fun loggedOut() = nav.navigate(Routes.LOGIN) { popUpTo(0) }
    fun loggedIn() = nav.navigate(Routes.HOME) { popUpTo(0) }

    /** Sign in with another login, as a new profile. */
    fun addProfile() = nav.navigate(Routes.ADD_PROFILE)
}

@Composable
fun AppNavigation(container: AppContainer) {
    val nav = rememberNavController()
    val context = LocalContext.current
    val actions = remember(nav) { Actions(nav, container, context.applicationContext) }

    // Decide the start destination once, from whether credentials are saved.
    var start by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        val creds = container.settings.currentCredentials()
        if (creds != null) container.appScope.launch { container.catalog.load(creds) }
        start = if (creds != null) Routes.HOME else Routes.LOGIN
    }

    val startDestination = start
    if (startDestination == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        return
    }

    // bunnyplayer://play/<id> (a reminder's "Watch", the TV home screen): play it, within the
    // favorites when it's one of them so ◀ ▶ go on from there.
    LaunchedEffect(Unit) {
        container.openChannel.filterNotNull().collect { streamId ->
            container.openChannel.value = null
            if (container.settings.currentCredentials() == null) return@collect
            val favorites = container.library.library.value.favorites
            val index = favorites.indexOfFirst { it.streamId == streamId }
            if (index >= 0) {
                actions.play("Favorites", favorites, index)
            } else {
                val catalog = withTimeoutOrNull(30_000) {
                    container.catalog.state.filterIsInstance<CatalogState.Ready>().first().catalog
                }
                catalog?.channels?.firstOrNull { it.streamId == streamId }?.let { actions.play(it.name, listOf(it), 0) }
            }
        }
    }

    // A reminder going off while the app is open: switch, or ask.
    var dueReminder by remember { mutableStateOf<Reminder?>(null) }
    LaunchedEffect(Unit) {
        container.reminders.due.collect { reminder ->
            container.reminders.consumed()
            if (reminder.autoSwitch) {
                Toast.makeText(context, "${reminder.title} – switching to ${reminder.channel.name}", Toast.LENGTH_LONG).show()
                container.openChannel.value = reminder.channel.streamId
            } else {
                dueReminder = reminder
            }
        }
    }
    dueReminder?.let { reminder ->
        val time = remember { DateFormat.getTimeInstance(DateFormat.SHORT) }
        AlertDialog(
            onDismissRequest = { dueReminder = null },
            title = { Text(reminder.title) },
            text = { Text("Starts at ${time.format(Date(reminder.start * 1000))} on ${reminder.channel.name}.") },
            confirmButton = {
                TextButton(onClick = {
                    dueReminder = null
                    container.openChannel.value = reminder.channel.streamId
                }) { Text("Watch") }
            },
            dismissButton = { TextButton(onClick = { dueReminder = null }) { Text("Not now") } },
        )
    }

    // A recording's notification: Recordings on Home.
    LaunchedEffect(Unit) {
        container.openRecordings.collect { open ->
            if (open && nav.currentDestination?.route != Routes.HOME) nav.popBackStack(Routes.HOME, inclusive = false)
        }
    }

    // Channels sent from a phone (this device acting as the TV).
    LaunchedEffect(Unit) {
        container.remote.commands.collect { command ->
            when (command) {
                is RemoteCommand.Play -> actions.playLocally(command.queue)
                is RemoteCommand.PlayRecording -> {
                    // In place of whatever plays (a channel, another recording).
                    container.pendingRecording = command
                    val route = nav.currentDestination?.route
                    if (route == Routes.LOGIN) nav.navigate(Routes.HOME) { popUpTo(0) }
                    nav.navigate(Routes.REMOTE_RECORDING) {
                        if (route == Routes.PLAYER || route == Routes.REMOTE_RECORDING) popUpTo(route) { inclusive = true }
                    }
                }
                else -> Unit
            }
        }
    }

    NavHost(navController = nav, startDestination = startDestination) {
        composable(Routes.LOGIN) { LoginScreen(container, onLoggedIn = actions::loggedIn) }
        composable(Routes.ADD_PROFILE) {
            LoginScreen(container, onLoggedIn = actions::loggedIn, addingProfile = true, onCancel = { actions.back() })
        }
        composable(Routes.HOME) { HomeScreen(container, actions) }
        composable(Routes.CATEGORY) { entry ->
            CategoryScreen(container, actions, categoryId = entry.arguments?.getString("id").orEmpty())
        }
        composable(Routes.LIST) { entry ->
            ListDetailScreen(container, actions, listId = entry.arguments?.getString("id").orEmpty())
        }
        composable(Routes.PICKER) { entry ->
            ChannelPickerScreen(container, actions, listId = entry.arguments?.getString("id").orEmpty())
        }
        composable(Routes.PLAYER) { PlayerScreen(container, onExit = { actions.back() }, onWatchRecording = actions::openRecording) }
        composable(Routes.REMOTE_RECORDING) {
            com.mwalczak.player.ui.recordings.RemoteRecordingScreen(container, onExit = { actions.back() })
        }
        composable(Routes.RECORDING) { entry ->
            com.mwalczak.player.ui.recordings.RecordingPlayerScreen(container, entry.arguments?.getString("id").orEmpty(), onExit = { actions.back() })
        }
    }
}

/** Where autoplay starts in [channels]: what [onTv] shows, else the most [recent] one in the list, else the top. */
internal fun autoplayStart(channels: List<Channel>, onTv: RemoteStatus?, recent: List<Channel>): Int =
    channels.indexOfFirst { onTv?.isPlaying(it) == true }.takeIf { it >= 0 }
        ?: recent.firstNotNullOfOrNull { watched -> channels.indexOfFirst { it.streamId == watched.streamId }.takeIf { it >= 0 } }
        ?: 0
