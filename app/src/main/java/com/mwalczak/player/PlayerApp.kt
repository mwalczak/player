package com.mwalczak.player

import android.app.Application
import android.content.Context
import com.mwalczak.player.cast.RemoteControl
import com.mwalczak.player.data.CatalogRepository
import com.mwalczak.player.data.CatalogState
import com.mwalczak.player.data.epg.EpgRepository
import com.mwalczak.player.data.epg.GuideUpdates
import com.mwalczak.player.data.reminders.ReminderStore
import com.mwalczak.player.data.recordings.RecordingStore
import com.mwalczak.player.data.tvhome.TvHome
import com.mwalczak.player.ui.player.PlayerController
import com.mwalczak.player.data.sync.SyncClient
import com.mwalczak.player.data.sync.SyncManager
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.Mutex
import com.mwalczak.player.data.Credentials
import com.mwalczak.player.data.FIRST_PROFILE
import com.mwalczak.player.data.ProfileStore
import com.mwalczak.player.data.withoutHidden
import com.mwalczak.player.data.Catalog
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import com.mwalczak.player.data.Channel
import com.mwalczak.player.data.LibraryStore
import com.mwalczak.player.data.SettingsStore
import com.mwalczak.player.data.XtreamClient
import com.mwalczak.player.update.Updater
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

const val USER_AGENT = "BunnyPlayer/0.1 (Linux; Android)"

/** What the player should play: a list of channels (category, favorites, a user list...) and where to start. */
data class PlaybackQueue(
    val title: String,
    val channels: List<Channel>,
    val startIndex: Int,
    /** Sent from another device (phone -> TV); that device just handed its stream over. */
    val fromRemote: Boolean = false,
    /** Start with autoplay on: move to the next channel every few minutes (see Settings). */
    val autoplay: Boolean = false,
)

class AppContainer(context: Context) {
    /** Background work never takes the app down: failures are recorded for the crash report instead. */
    val appScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate +
            CoroutineExceptionHandler { _, error -> CrashReports.record(context, "Background error (app kept running)", error) },
    )

    val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .addInterceptor { chain ->
            chain.proceed(chain.request().newBuilder().header("User-Agent", USER_AGENT).build())
        }
        .build()

    val settings = SettingsStore(context)
    /** Profiles on this device; each has its own login, favorites, lists, sync and guide. */
    val profiles = ProfileStore(context)
    val xtream = XtreamClient(httpClient)
    val catalog = CatalogRepository(context, xtream)
    val library = LibraryStore(context, appScope, profiles.current.id)
    val updater = Updater(context, httpClient, appScope, BuildConfig.VERSION_CODE)
    val remote = RemoteControl(context, httpClient, settings, catalog, library, appScope)
    val epg = EpgRepository(context, httpClient, xtream, appScope, profiles.current.id)
    val reminders = ReminderStore(context, appScope).also { it.reschedule() }
    /** Shows recorded to this device; while one records, the account's only stream is taken. */
    val recordings = RecordingStore(context, appScope)
    val tvHome = TvHome(context, appScope)

    /** The catalog without the hidden categories: what Live TV, Search and the guide offer. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val browsable: StateFlow<Catalog?> =
        combine(catalog.state, library.library.map { it.hiddenCategories }.distinctUntilChanged()) { state, hidden ->
            (state as? CatalogState.Ready)?.catalog to hidden
        }
            .distinctUntilChanged()
            .mapLatest { (all, hidden) -> all?.let { withContext(Dispatchers.Default) { it.withoutHidden(hidden) } } }
            .stateIn(appScope, SharingStarted.Eagerly, null)

    /** Every player in use (full screen, browsing preview): stopped while the app is in the background. */
    val players = mutableSetOf<PlayerController>()

    /** True while the player screen is open: going home then shrinks it into a small window (phone, tablet). */
    val inPlayer = MutableStateFlow(false)

    /** True while the app is shown as that small window (picture-in-picture). */
    val inPictureInPicture = MutableStateFlow(false)

    /** ⏮ / ⏭ pressed on the small window: "previous" or "next". */
    val pictureInPictureCommands = MutableSharedFlow<String>(extraBufferCapacity = 4)

    /** Serves this phone's recordings to the TV (only while one plays there). */
    val recordingServer = com.mwalczak.player.cast.RecordingFileServer()

    /**
     * Plays recording [id] on [device] from [positionMs]: this phone serves the file on the local
     * network (no stream from the provider), kept going with the screen off until the TV stops.
     */
    suspend fun castRecording(device: com.mwalczak.player.cast.RemoteDevice, id: String, positionMs: Long): Result<Unit> {
        val recording = recordings.get(id) ?: return Result.failure(IllegalStateException("It isn't on this phone any more"))
        val file = recording.file?.let(::File)?.takeIf { it.exists() && it.length() > 0 }
            ?: return Result.failure(IllegalStateException("Nothing recorded yet"))
        val path = withContext(Dispatchers.IO) { runCatching { recordingServer.share(file) } }.getOrElse { return Result.failure(it) }
        com.mwalczak.player.cast.RecordingCastService.start(appContext, id, recording.title, path, device)
        return remote.playRecording(device, recordingServer.port, path, recording.title, positionMs, growing = recordings.active.value?.id == id)
            .map { }
            .onFailure { com.mwalczak.player.cast.RecordingCastService.stop(appContext) }
    }

    /** A phone's recording to play here (this device being the TV), until its screen opens. */
    var pendingRecording: com.mwalczak.player.cast.RemoteCommand.PlayRecording? = null

    /** bunnyplayer://recordings (a recording's notification): show Recordings. */
    val openRecordings = MutableStateFlow(false)

    /** A channel to open (bunnyplayer://play/<id> from a reminder or the TV home screen), until it's played. */
    val openChannel = MutableStateFlow<Int?>(null)
    val sync = SyncManager(context, SyncClient(httpClient), settings, library, catalog, appScope, profiles.current.id)

    private val switching = Mutex()
    private val appContext = context.applicationContext

    /**
     * Uses another profile: the current one's setup is uploaded first, then its favorites, lists,
     * sync state, guide, channel list and login are swapped for [id]'s.
     */
    suspend fun switchProfile(id: String) = switching.withLock {
        val profile = profiles.get(id) ?: return@withLock
        if (profile.id == profiles.current.id) return@withLock
        runCatching { sync.syncNow() }
        val creds = profile.credentials
        // Swapped as a whole, with sync held, so it never sees one profile's login with another's favorites.
        sync.holdWhile {
            profiles.setActive(id)
            library.switchTo(id)
            sync.switchProfile(id)
            epg.switchTo(id)
            catalog.forget()
            if (creds != null) settings.saveCredentials(creds) else settings.clearCredentials()
        }
        if (creds != null) {
            sync.syncNowInBackground() // its own setup, saved online for its login
            appScope.launch {
                catalog.load(creds)
                // Its own guide: built for its channels if it has none yet (downloaded files are shared).
                updateGuideIfStale()
            }
        }
    }

    /** A new profile for [creds] (already checked with the server), switched to at once. */
    suspend fun addProfile(name: String, creds: Credentials) {
        val profile = profiles.add(name, creds)
        switchProfile(profile.id)
    }

    /** Removes a profile that isn't in use, with its favorites, lists, guide and sync state. */
    fun removeProfile(id: String) {
        val profile = profiles.get(id) ?: return
        if (id == profiles.current.id || id == FIRST_PROFILE) return
        profiles.remove(id)
        File(appContext.filesDir, profile.scoped("library.json")).delete()
        appContext.deleteDatabase(profile.scoped("epg.db"))
        appContext.deleteSharedPreferences(profile.scoped("sync"))
    }

    init {
        // Recordings due while the app wasn't running (or after a reboot) start now.
        appScope.launch { recordings.reschedule() }
        // Whatever login is in use belongs to the current profile (first sign-in, signing in again).
        appScope.launch { settings.credentials.collect { profiles.updateCurrentLogin(it) } }
        // The provider renumbers its categories when one is added or removed: keep pins (and
        // favorites and lists) on the same things by name whenever the catalog or library changes.
        appScope.launch {
            catalog.state.map { (it as? CatalogState.Ready)?.catalog }.filterNotNull().distinctUntilChanged()
                .collect { library.fitTo(it, channelsToo = true) }
        }
        appScope.launch {
            library.library.collect { catalog.catalog?.let { c -> library.fitTo(c, channelsToo = false) } }
        }
        // The nightly guide update follows its settings; on start, catch up if the night was missed.
        appScope.launch {
            combine(settings.guideAutoUpdate, settings.epg) { auto, guide -> (auto && guide.enabled) to guide.wifiOnly }
                .distinctUntilChanged()
                .collect { (enabled, wifiOnly) -> GuideUpdates.schedule(context, enabled, wifiOnly) }
        }
        appScope.launch {
            delay(30_000) // after start-up, not during it
            updateGuideIfStale()
        }
        // Favorites as the app's row on the TV home screen.
        if (tvHome.supported) {
            appScope.launch {
                library.library.map { it.favorites }.distinctUntilChanged().collect { tvHome.publishFavorites(it) }
            }
        }
    }

    /** Current time in epoch seconds, ticking every 30 s, for "now" lines and progress bars. */
    val clock: StateFlow<Long> = flow {
        while (true) {
            emit(System.currentTimeMillis() / 1000)
            delay(30_000)
        }
    }.stateIn(appScope, SharingStarted.WhileSubscribed(5_000), System.currentTimeMillis() / 1000)

    /** Downloads and builds the guide. Only on request (Settings), never automatically for now. */
    /**
     * Brings the guide up to date when it's more than a day old (or its sources changed): the
     * nightly update, and on start when the night was missed. Loads the channel list first when
     * the app isn't open.
     */
    suspend fun updateGuideIfStale() {
        val creds = settings.currentCredentials() ?: return
        val guide = settings.epg.first()
        if (!guide.enabled || !settings.guideAutoUpdate.first()) return
        if (catalog.catalog == null) catalog.load(creds)
        val current = catalog.catalog ?: return
        epg.refresh(creds, current, guide, guidePriority(), force = false)
    }

    suspend fun refreshEpg() {
        val creds = settings.currentCredentials() ?: return
        val current = catalog.catalog ?: return
        epg.refresh(creds, current, settings.epg.first(), guidePriority(), force = true)
    }

    /** Favorites and list channels get the provider's guide first when no XMLTV guide covers them. */
    private fun guidePriority(): List<Channel> = library.library.value.let { lib -> lib.favorites + lib.lists.flatMap { it.channels } }

    /** When the browsing preview last let go of its stream (it hands over to full screen). */
    @Volatile var previewStoppedAtMillis: Long = 0

    /** When full screen last let go of its stream (the preview behind it takes over). */
    @Volatile var playerStoppedAtMillis: Long = 0

    /** The channel full screen played last, so the list behind it can put the remote back on it. */
    @Volatile var lastPlayedStreamId: Int? = null

    /** Set right before navigating to the player screen. */
    var pendingQueue: PlaybackQueue? = null
}

class PlayerApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        CrashReports.install(this)
        container = AppContainer(this)
    }
}

val Context.appContainer: AppContainer get() = (applicationContext as PlayerApp).container
