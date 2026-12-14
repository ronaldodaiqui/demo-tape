package app.demotape

import android.app.Application
import android.content.Intent
import androidx.compose.runtime.mutableStateMapOf
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.demotape.audio.AudioEngine
import app.demotape.audio.Calibration
import app.demotape.audio.ClipAudio
import app.demotape.audio.Exporter
import app.demotape.audio.Drums
import app.demotape.audio.FileSink
import app.demotape.audio.Metronome
import app.demotape.audio.SR
import app.demotape.audio.SongSource
import app.demotape.audio.Tuner
import app.demotape.data.Clip
import app.demotape.data.OutputDevice
import app.demotape.data.PatternLibrary
import app.demotape.data.OutputKind
import app.demotape.data.Outputs
import app.demotape.data.Song
import app.demotape.data.SongRepository
import app.demotape.data.SyncInfo
import app.demotape.data.SyncStore
import app.demotape.data.TRACKS
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/** Waveform of the take being recorded right now. */
class LiveTake(val track: Int, val from: Long, val peaks: ByteArray)

/**
 * A songwriting timer for one song. Running: counts down to [endAt] (wall clock). Paused:
 * [pausedLeft] is what's left. [up]: time ran out (and was acknowledged or is being shown).
 */
data class SongTimer(
    val songId: String,
    val minutes: Int,
    val endAt: Long,
    val pausedLeft: Long? = null,
    val up: Boolean = false,
) {
    fun left(now: Long): Long = pausedLeft ?: (endAt - now).coerceAtLeast(0L)
}

/** A song at a glance, for the song list: where its sound starts and ends, and a small waveform. */
class SongOverview(
    val start: Long,
    val end: Long,
    val bars: FloatArray,
    /** The loudest track in each bar (for its color). */
    val barTracks: IntArray,
    /** The track carrying the most sound overall. */
    val mainTrack: Int,
)

/** The take being lined up by hand. [atOpen] is its nudge when the panel opened. */
data class NudgeState(
    val clipId: String,
    val track: Int,
    val atOpen: Long,
    val remember: Boolean,
    /** The take's trim when line-up opened, so trimming can be undone. */
    val openStart: Long = 0L,
    val openSkip: Long = 0L,
    val openLength: Long = 0L,
    val openVideo: Long = 0L,
)

sealed class CalState {
    abstract val thenRecord: Int?

    data class Intro(override val thenRecord: Int?) : CalState()
    data class Running(val clicks: LongArray, override val thenRecord: Int?) : CalState()
    data class Done(val delayMs: Int, override val thenRecord: Int?) : CalState()
    data class Failed(val reason: String, override val thenRecord: Int?) : CalState()
}

internal class TakeCtx(
    val id: String,
    val track: Int,
    val from: Long,
    val playFrom: Long,
    /** Linear playback frame where the take begins (after count-in, or the punch point). */
    val kRec: Long,
    /** Linear playback frame when capture started (0, or the punch point). */
    val kCap: Long,
    val sink: FileSink,
    val player: AudioEngine.Player,
    val device: String,
) {
    /** Video is being filmed alongside this take. */
    var filming = false
}

class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val ctx = app
    private val repo = SongRepository(File(app.filesDir, "songs"))
    private val audio = ClipAudio(repo)
    val engine = AudioEngine(app)
    private val outputs = Outputs(app)
    private val sync = SyncStore(app)

    val songs = MutableStateFlow<List<Song>>(emptyList())
    val song = MutableStateFlow<Song?>(null)
    val peaks = mutableStateMapOf<String, ByteArray>()
    val armed = MutableStateFlow(-1)
    val recordingTrack = MutableStateFlow(-1)
    val playhead = MutableStateFlow(0L)
    val lastTake = MutableStateFlow<String?>(null)
    val liveTake = MutableStateFlow<LiveTake?>(null)
    val nudge = MutableStateFlow<NudgeState?>(null)
    val syncPrompt = MutableStateFlow<OutputDevice?>(null)
    val cal = MutableStateFlow<CalState?>(null)
    val busy = MutableStateFlow<String?>(null)

    val tuner = Tuner(engine).also {
        it.a4 = app.getSharedPreferences("tuner", 0).getFloat("a4", 440f)
    }
    val tunerOpen = MutableStateFlow(false)

    val video = VideoRecorder(app)
    val videoMode = MutableStateFlow(false)
    val tunerA4 = MutableStateFlow(tuner.a4)

    /** While counting in before a take: the song frame where recording begins. */
    val countInTo = MutableStateFlow<Long?>(null)
    val messages = MutableSharedFlow<String>(extraBufferCapacity = 8)

    val output: StateFlow<OutputDevice> = outputs.current
    val currentSync: StateFlow<SyncInfo?> =
        combine(outputs.current, sync.version) { d, _ -> sync.get(d.key) }
            .stateIn(viewModelScope, SharingStarted.Eagerly, sync.get(outputs.current.value.key))

    private val transport = Mutex()
    private var source: SongSource? = null
    private var take: TakeCtx? = null
    private var saveJob: Job? = null
    private var liveJob: Job? = null
    private var endWatch: Job? = null
    private var lastPlayFrom = 0L

    /** Raw samples of a take, for drawing detailed waveforms when zoomed in. */
    fun samples(clipId: String): java.nio.ShortBuffer? {
        val s = song.value ?: return null
        return audio.get(s.id, clipId)
    }

    init {
        viewModelScope.launch {
            songs.value = withContext(Dispatchers.IO) {
                // Songs left empty (nothing recorded, no notes) aren't kept. A song whose take was
                // cut short by a crash is kept, so the take can still be recovered.
                repo.list().filter { s ->
                    val drop = s.isBlank && repo.readRecording(s.id) == null
                    if (drop) repo.delete(s.id)
                    !drop
                }
            }
        }
    }

    // ------------------------------------------------------------ interruptions

    private val noisy = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: android.content.Context?, i: Intent?) {
            interrupt(null)
        }
    }

    private val audioManager = app.getSystemService(android.media.AudioManager::class.java)
    private val focusRequest = android.media.AudioFocusRequest.Builder(android.media.AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(
            android.media.AudioAttributes.Builder()
                .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
        )
        .setOnAudioFocusChangeListener { change ->
            // A call, an alarm, or another app playing: stop and keep what was recorded.
            // Brief "duck" requests (notification sounds) are ignored.
            if (change == android.media.AudioManager.AUDIOFOCUS_LOSS ||
                change == android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
            ) interrupt(null)
        }
        .build()

    init {
        // Headphones unplugged or Bluetooth dropped: stop instead of blasting the phone speaker.
        androidx.core.content.ContextCompat.registerReceiver(
            app,
            noisy,
            android.content.IntentFilter(android.media.AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    private fun takeFocus() {
        audioManager.requestAudioFocus(focusRequest)
    }

    /** Stops playback (and recording, keeping the take). */
    private fun interrupt(reason: String?) = launchT {
        if (take != null) {
            stopTakeLocked()
            if (reason != null) msg(reason)
        } else if (engine.playing.value) {
            engine.stopPlayback()
            playhead.value = engine.position.value
        }
    }

    private fun spaceLeft(): Long = ctx.filesDir.usableSpace

    private fun msg(s: String) {
        messages.tryEmit(s)
    }

    private fun launchT(block: suspend () -> Unit) {
        viewModelScope.launch { transport.withLock { block() } }
    }

    // ------------------------------------------------------------ saved state
    //
    // Changes are written as you go, so nothing is lost if the app dies. On top of that, a song
    // opened from the list remembers how it was when opened (or last saved): leaving it with
    // changes asks Save / Don't save / Save as new song.

    private var savedState: Song? = null
    private var newThisSession = false
    val unsaved = MutableStateFlow(false)
    val closePrompt = MutableStateFlow(false)

    private fun refreshUnsaved(n: Song? = song.value) {
        val o = savedState
        unsaved.value = !newThisSession && o != null && n != null && describe(o, n) != null
    }

    /** Back / close: ask first if an opened song has unsaved changes. */
    fun requestClose() {
        // (An opened song emptied out is still a change to it, so it still asks.)
        if (take == null && unsaved.value) closePrompt.value = true else closeSong()
    }

    fun dismissClosePrompt() {
        closePrompt.value = false
    }

    /** Marks the current state as saved. */
    fun save() {
        val s = song.value ?: return
        savedState = s
        newThisSession = false
        refreshUnsaved()
        scheduleSave(s)
        msg("Saved")
    }

    fun closeAndSave() {
        closePrompt.value = false
        closeSong()
    }

    /** Leaves the song as it was when opened (or last saved). Takes recorded since are removed. */
    fun closeAndDiscard() {
        closePrompt.value = false
        launchT { revertToSaved() }
        closeSong()
    }

    /** Puts the current version in a new song, keeps the original as it was saved, and goes back to the list. */
    fun closeAndSaveAsNew() {
        closePrompt.value = false
        launchT {
            val n = copyCurrent() ?: return@launchT
            revertToSaved()
            msg("Saved as “${n.name}”")
        }
        closeSong()
    }

    /** ⋮ Save as new song: copy the current version and keep working in the copy. */
    fun saveAsNew() = launchT {
        if (take != null) return@launchT
        engine.stopPlayback()
        val n = copyCurrent() ?: return@launchT
        if (!newThisSession) revertToSaved()
        song.value?.let { s -> withContext(Dispatchers.IO) { repo.cleanup(s) } }
        openSongNow(n.id)
        songs.value = withContext(Dispatchers.IO) { repo.list() }
        msg("Now working in “${n.name}”")
    }

    private suspend fun copyCurrent(): Song? {
        val s = song.value ?: return null
        saveJob?.cancel()
        val names = withContext(Dispatchers.IO) { repo.list() }.map { it.name }.toSet()
        val name = nextVersionName(s.name, names)
        return withContext(Dispatchers.IO) {
            try {
                repo.save(s)
                repo.duplicate(s, name)
            } catch (e: Exception) {
                android.util.Log.e("DemoTape", "copy failed", e)
                msg("Couldn't make the copy. Your phone may be out of space.")
                null
            }
        }
    }

    private suspend fun revertToSaved() {
        val o = savedState ?: return
        saveJob?.cancel()
        song.value = o
        source?.song = o
        withContext(Dispatchers.IO) { saveSafely(o) }
        refreshUnsaved()
    }

    /** "Song" becomes "Song v2", "Song v2" becomes "Song v3", skipping names already taken. */
    private fun nextVersionName(name: String, taken: Set<String>): String {
        val m = Regex("^(.*) v(\\d+)$").find(name)
        val base = m?.groupValues?.get(1) ?: name
        var v = (m?.groupValues?.get(2)?.toIntOrNull() ?: 1) + 1
        while ("$base v$v" in taken) v++
        return "$base v$v"
    }

    private fun updateSong(save: Boolean = true, f: (Song) -> Song) {
        val s = song.value ?: return
        var n = f(s).copy(modified = System.currentTimeMillis())
        if (n.bpm != s.bpm) n = loopKeepsBars(s, n)
        // Switching on the click or the drums brings the grid with it.
        if ((n.click && !s.click) || (n.drumsOn && !s.drumsOn)) n = n.copy(grid = true)
        remember(s, n)
        song.value = n
        source?.song = n
        syncLoop(n)
        refreshUnsaved(n)
        if (save) scheduleSave(n)
    }

    // ------------------------------------------------------------ undo / redo

    private val undoStack = ArrayDeque<Pair<Song, String>>()
    private val redoStack = ArrayDeque<Pair<Song, String>>()
    private var lastChange = 0L
    private var lastLabel = ""
    val canUndo = MutableStateFlow(false)
    val canRedo = MutableStateFlow(false)

    /**
     * Keeps the state before each change. A run of quick changes of the same kind (dragging a
     * fader, typing notes, sliding the tempo) counts as one step.
     */
    private fun remember(old: Song, new: Song) {
        val label = describe(old, new) ?: return
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastChange > 700 || label != lastLabel || undoStack.isEmpty()) {
            undoStack.addLast(old to label)
            while (undoStack.size > 100) undoStack.removeFirst()
        }
        lastChange = now
        lastLabel = label
        redoStack.clear()
        canUndo.value = true
        canRedo.value = false
    }

    private fun clearHistory() {
        undoStack.clear()
        redoStack.clear()
        canUndo.value = false
        canRedo.value = false
        lastLabel = ""
    }

    fun undo() = launchT {
        if (take != null) return@launchT
        val cur = song.value ?: return@launchT
        val (prev, label) = undoStack.removeLastOrNull() ?: return@launchT
        redoStack.addLast(cur to label)
        restore(prev)
        msg("Undid $label · hold ↶ to redo")
    }

    fun redo() = launchT {
        if (take != null) return@launchT
        val cur = song.value ?: return@launchT
        val (next, label) = redoStack.removeLastOrNull() ?: return@launchT
        undoStack.addLast(cur to label)
        restore(next)
        msg("Redid $label")
    }

    private suspend fun restore(s: Song) {
        val n = s.copy(modified = System.currentTimeMillis())
        song.value = n
        source?.song = n
        syncLoop(n)
        refreshUnsaved(n)
        scheduleSave(n)
        lastChange = 0L
        canUndo.value = undoStack.isNotEmpty()
        canRedo.value = redoStack.isNotEmpty()
        if (nudge.value?.clipId?.let { id -> n.clips.none { it.id == id } } == true) nudge.value = null
        if (lastTake.value?.let { id -> n.clips.none { it.id == id } } == true) lastTake.value = null
        // Bring back waveforms for takes that return.
        val missing = n.clips.map { it.audioId }.toSet().filter { it !in peaks }
        if (missing.isNotEmpty()) {
            val loaded = withContext(Dispatchers.IO) { missing.mapNotNull { f -> repo.loadPeaks(n.id, f)?.let { f to it } } }
            loaded.forEach { (f, p) -> peaks[f] = p }
        }
    }

    /** A short name for what changed, or null if nothing the user would undo did. */
    private fun describe(a: Song, b: Song): String? {
        if (a.markers != b.markers) {
            return when {
                b.markers.size > a.markers.size -> "new marker"
                b.markers.size < a.markers.size -> "deleted marker"
                else -> "marker change"
            }
        }
        if (a.clips != b.clips) {
            val ai = a.clips.associateBy { it.id }
            val bi = b.clips.associateBy { it.id }
            val added = b.clips.filter { it.id !in ai }
            val removed = a.clips.filter { it.id !in bi }
            return when {
                added.isNotEmpty() -> "take on track ${added[0].track + 1}"
                removed.isNotEmpty() -> "deleted take on track ${removed[0].track + 1}"
                else -> {
                    // (Same takes in a different order: still a change, just not a specific one.)
                    val ch = b.clips.firstOrNull { ai[it.id] != it } ?: return "take change"
                    val o = ai.getValue(ch.id)
                    when {
                        o.hidden != ch.hidden -> "pass change"
                        o.gainDb != ch.gainDb -> "take volume"
                        o.videoHidden != ch.videoHidden || o.videoRotation != ch.videoRotation -> "video change"
                        o.note != ch.note -> "take note"
                        o.declick != ch.declick || o.denoise != ch.denoise -> "clean-up"
                        o.length == ch.length && o.skip == ch.skip -> "line-up"
                        else -> "trim"
                    }
                }
            }
        }
        if (a.bpm != b.bpm) return "tempo change"
        if (a.beatsPerBar != b.beatsPerBar) return "beats per bar"
        if (a.click != b.click || a.countIn != b.countIn || a.clickVolume != b.clickVolume) return "metronome change"
        if (a.drumsOn != b.drumsOn || a.drumRows != b.drumRows || a.drumBars != b.drumBars ||
            a.drumVolume != b.drumVolume || a.drumSwing != b.drumSwing
        ) return "drums change"
        if (a.loopOn != b.loopOn || a.loopStart != b.loopStart || a.loopEnd != b.loopEnd) return "loop change"
        if (a.grid != b.grid) return "grid"
        if (a.tracks != b.tracks) {
            val t = (0 until TRACKS).first { a.tracks[it] != b.tracks[it] }
            val x = a.tracks[t]
            val y = b.tracks[t]
            val what = when {
                x.volume != y.volume -> "fader"
                x.muted != y.muted -> "mute"
                x.solo != y.solo -> "solo"
                x.name != y.name -> "name"
                x.pan != y.pan -> "pan"
                x.tape != y.tape -> "tape"
                x.trim != y.trim -> "trim level"
                else -> "tone"
            }
            return "track ${t + 1} $what"
        }
        if (a.notes != b.notes) return "notes edit"
        if (a.name != b.name) return "rename"
        return null
    }

    /**
     * Tempo change: a loop that sits on the beat grid, with no takes inside it, stretches to keep
     * the same beats (it's a loop of drums or click). A loop around recorded audio stays put.
     */
    private fun loopKeepsBars(old: Song, n: Song): Song {
        if (!old.gridOn || !old.hasLoop || n.loopStart != old.loopStart || n.loopEnd != old.loopEnd) return n
        if (old.visibleClips.any { it.pos < old.loopEnd && it.end > old.loopStart }) return n
        val b0 = Metronome.beatLength(old.bpm)
        val b1 = Metronome.beatLength(n.bpm)
        fun onBeat(x: Long) = kotlin.math.abs(x / b0 - Math.round(x / b0)) < 0.01
        if (!onBeat(old.loopStart) || !onBeat(old.loopEnd)) return n
        return n.copy(
            loopStart = Math.round(Math.round(old.loopStart / b0) * b1),
            loopEnd = Math.round(Math.round(old.loopEnd / b0) * b1),
        )
    }

    private fun syncLoop(s: Song) {
        if (s.loopOn && s.hasLoop) engine.setLoop(s.loopStart, s.loopEnd) else engine.setLoop(-1L, -1L)
    }

    private fun scheduleSave(s: Song) {
        saveJob?.cancel()
        saveJob = viewModelScope.launch(Dispatchers.IO) {
            delay(300)
            saveSafely(s)
        }
    }

    private var saveFailedAt = 0L

    /**
     * Writes the song, and if that fails (almost always a full phone) says so instead of
     * crashing. Call off the main thread.
     */
    private fun saveSafely(s: Song): Boolean = try {
        repo.save(s)
        true
    } catch (e: Exception) {
        android.util.Log.e("DemoTape", "save failed", e)
        val now = android.os.SystemClock.uptimeMillis()
        if (now - saveFailedAt > 10_000) {
            saveFailedAt = now
            msg("Couldn't save. Your phone may be out of space.")
        }
        false
    }

    private fun newId() = UUID.randomUUID().toString().replace("-", "").take(12)

    // ------------------------------------------------------------ songs

    fun newSong() = viewModelScope.launch { createAndOpen() }

    // ------------------------------------------------------------ timed song

    val timer = MutableStateFlow<SongTimer?>(null)

    /** "Time's up" is showing. */
    val timeUp = MutableStateFlow(false)
    private var timerJob: kotlinx.coroutines.Job? = null

    /** A new song with a countdown: write something in [minutes]. */
    fun startTimedSong(minutes: Int) = viewModelScope.launch {
        createAndOpen()
        val id = song.value?.id ?: return@launch
        timer.value = SongTimer(id, minutes, System.currentTimeMillis() + minutes * 60_000L)
        watchTimer()
    }

    private fun watchTimer() {
        timerJob?.cancel()
        timerJob = viewModelScope.launch {
            while (true) {
                delay(250)
                val t = timer.value ?: break
                if (t.up || t.pausedLeft != null) continue
                // Never interrupt a take: time's up waits until recording stops.
                if (t.left(System.currentTimeMillis()) == 0L && take == null) {
                    timer.value = t.copy(up = true)
                    timeUp.value = true
                }
            }
        }
    }

    fun pauseTimer() {
        val t = timer.value ?: return
        if (t.pausedLeft == null && !t.up) timer.value = t.copy(pausedLeft = t.left(System.currentTimeMillis()))
    }

    fun resumeTimer() {
        val t = timer.value ?: return
        val left = t.pausedLeft ?: return
        timer.value = t.copy(endAt = System.currentTimeMillis() + left, pausedLeft = null)
    }

    /** More time (also from "time's up"). */
    fun addTime(minutes: Int) {
        val t = timer.value ?: return
        val now = System.currentTimeMillis()
        val add = minutes * 60_000L
        timer.value = if (t.pausedLeft != null) t.copy(pausedLeft = t.pausedLeft + add)
        else t.copy(endAt = maxOf(t.endAt, now) + add, up = false)
        timeUp.value = false
    }

    fun stopTimer() {
        timer.value = null
        timeUp.value = false
        timerJob?.cancel()
    }

    fun dismissTimeUp() {
        timeUp.value = false
    }

    /** From "time's up": play the song from the top. */
    fun listenBack() = launchT {
        timeUp.value = false
        if (take != null) return@launchT
        engine.stopPlayback()
        startPlaybackLocked(0L)
    }

    private suspend fun createAndOpen() {
        // A session date in numbers, in the order people write dates where you are
        // (10-29-2026 21-45 in the US, 29-10-2026 21-45 in most places, 2026-10-29 21-45 in some).
        val loc = Locale.getDefault()
        val pattern = android.text.format.DateFormat.getBestDateTimePattern(loc, "MMddyyyy")
            .replace(Regex("[^Mdy]+"), "-").trim('-')
        // Plus the time (24-hour, numbers only), since there are often a few ideas a day.
        val base = SimpleDateFormat("$pattern HH-mm", loc).format(Date())
        val names = withContext(Dispatchers.IO) { repo.list() }.map { it.name }.toSet()
        var name = base
        var i = 2
        while (name in names) name = "$base (${i++})"
        val s = withContext(Dispatchers.IO) { repo.create(name) }
        openSongNow(s.id)
        newThisSession = true
    }

    /** From the New song widget or shortcut: a fresh song, track 1 armed, not recording. */
    fun newSongFromOutside() = launchT {
        if (take != null || cal.value != null) return@launchT
        nudge.value = null
        engine.stopPlayback()
        videoMode.value = false
        video.unbind()
        song.value?.let { s ->
            saveJob?.cancel()
            withContext(Dispatchers.IO) { saveSafely(s) }
        }
        createAndOpen()
        songs.value = withContext(Dispatchers.IO) { repo.list() }
    }

    /**
     * Instant capture: a fresh song, already recording on track 1. Used by the home-screen
     * widget, the app-icon shortcut and the record button on the song list. Mic permission
     * must already be granted.
     */
    fun quickCapture() = launchT {
        if (take != null || cal.value != null) return@launchT
        if (!micAllowed()) return@launchT
        // Put away whatever song is open.
        nudge.value = null
        engine.stopPlayback()
        videoMode.value = false
        video.unbind()
        song.value?.let { s ->
            saveJob?.cancel()
            withContext(Dispatchers.IO) { saveSafely(s) }
        }
        createAndOpen()
        armed.value = 0
        startTakeLocked(0)
        songs.value = withContext(Dispatchers.IO) { repo.list() }
    }

    /**
     * Opens a song from the list. If it was playing there, it keeps playing from the same spot
     * (the list's player keeps going while the song loads, then hands over).
     */
    fun openSong(id: String) = viewModelScope.launch {
        val carry = previewing.value == id
        if (!carry) stopPreviewNow()
        openSongNow(id)
        if (carry && previewing.value == id && song.value?.id == id) {
            launchT {
                val at = engine.position.value
                previewPlayer = null
                previewing.value = null
                engine.stopPlayback()
                startPlaybackLocked(at)
            }
        } else if (carry) {
            stopPreviewNow()
        }
    }

    // ------------------------------------------------------------ song list: overview & preview

    private val overviews = HashMap<String, SongOverview>()

    /** The song's overview (cached until the song changes), or null if nothing's recorded. */
    suspend fun overview(s: Song): SongOverview? = withContext(Dispatchers.IO) {
        val key = "${s.id}:${s.modified}"
        synchronized(overviews) { overviews[key] }?.let { return@withContext it }
        val o = buildOverview(s) ?: return@withContext null
        synchronized(overviews) { overviews[key] = o }
        o
    }

    /**
     * Finds where the sound really starts and ends (ignoring silence at either end, like bars
     * of nothing before you start playing), and squeezes that into a few dozen levels.
     */
    private fun buildOverview(s: Song): SongOverview? {
        val hop = app.demotape.audio.PEAK_HOP
        val heard = s.visibleClips.filter { s.audible(it.track) }.ifEmpty { s.visibleClips }
        val withPeaks = heard.mapNotNull { c -> repo.loadPeaks(s.id, c.audioId)?.let { c to it } }
        if (withPeaks.isEmpty()) return null
        fun eachHop(c: Clip, p: ByteArray, f: (Long, Float) -> Unit) {
            val g = c.gainLin
            val org = c.pos - c.skip
            val k0 = (c.skip / hop).toInt()
            val k1 = minOf(p.size / 2, ((c.skip + c.length + hop - 1) / hop).toInt())
            for (k in k0 until k1) {
                val v = maxOf(abs(p[2 * k].toInt()), abs(p[2 * k + 1].toInt())) / 127f * g
                f(org + k.toLong() * hop, v)
            }
        }
        val threshold = 0.03f // about -30 dB: quieter than this counts as silence
        var first = Long.MAX_VALUE
        var last = Long.MIN_VALUE
        for ((c, p) in withPeaks) eachHop(c, p) { at, v ->
            if (v > threshold) {
                if (at < first) first = at
                if (at + hop > last) last = at + hop
            }
        }
        if (first == Long.MAX_VALUE) {
            first = withPeaks.minOf { it.first.pos }
            last = withPeaks.maxOf { it.first.end }
        }
        // A breath before the first note and after the last, so nothing is cut off.
        first = maxOf(0L, first - SR / 5)
        last += SR / 5
        val n = 56
        val bars = FloatArray(n)
        val barTracks = IntArray(n) { -1 }
        val total = DoubleArray(TRACKS)
        val span = (last - first).coerceAtLeast(1L)
        for ((c, p) in withPeaks) eachHop(c, p) { at, v ->
            if (at >= first && at < last) {
                val i = ((at - first) * n / span).toInt().coerceIn(0, n - 1)
                if (v > bars[i]) {
                    bars[i] = v
                    barTracks[i] = c.track
                }
                total[c.track] += v.toDouble()
            }
        }
        // Lift quiet parts a little so a small waveform still reads.
        for (i in bars.indices) bars[i] = Math.pow(bars[i].coerceAtMost(1f).toDouble(), 0.6).toFloat()
        val main = total.indices.maxBy { total[it] }
        for (i in barTracks.indices) if (barTracks[i] < 0) barTracks[i] = main
        return SongOverview(first, last, bars, barTracks, main)
    }

    /** Which song is playing from the list, if any. */
    val previewing = MutableStateFlow<String?>(null)
    private var previewPlayer: AudioEngine.Player? = null

    /** Plays a song from the list, from where its sound starts to where it ends (or stops it). */
    fun togglePreview(s: Song) = launchT {
        if (previewing.value == s.id) {
            stopPreviewNow()
            return@launchT
        }
        if (song.value != null || take != null) return@launchT
        val o = overview(s) ?: return@launchT
        engine.stopPlayback()
        takeFocus()
        val p = engine.play(SongSource(s, audio), o.start, loops = false, stopAt = o.end)
        previewPlayer = p
        previewing.value = s.id
        viewModelScope.launch {
            p.done.await()
            if (previewPlayer === p) {
                previewPlayer = null
                previewing.value = null
            }
        }
    }

    /**
     * Plays a song from the list starting at [frame] (tapping or dragging its waveform). If it's
     * already playing, jumps there.
     */
    fun previewFrom(s: Song, frame: Long) = launchT {
        if (song.value != null || take != null) return@launchT
        val o = overview(s) ?: return@launchT
        val from = frame.coerceIn(o.start, (o.end - SR / 4).coerceAtLeast(o.start))
        engine.stopPlayback()
        takeFocus()
        val p = engine.play(SongSource(s, audio), from, loops = false, stopAt = o.end)
        previewPlayer = p
        previewing.value = s.id
        viewModelScope.launch {
            p.done.await()
            if (previewPlayer === p) {
                previewPlayer = null
                previewing.value = null
            }
        }
    }

    /** ♥ on the song list. Doesn't count as an edit (the song keeps its place and date). */
    fun toggleKeeper(id: String) = viewModelScope.launch {
        withContext(Dispatchers.IO) {
            repo.load(id)?.let { repo.save(it.copy(keeper = !it.keeper)) }
        }
        songs.value = withContext(Dispatchers.IO) { repo.list() }
    }

    private suspend fun stopPreviewNow() {
        if (previewing.value == null) return
        previewPlayer = null
        previewing.value = null
        engine.stopPlayback()
    }

    /**
     * If the app died while recording, the take's audio is still on disk but not in the song.
     * Adds it back (placed where recording started; Line up can fine-tune it). Returns the song
     * with the take and its track, or null if there was nothing to recover.
     */
    private fun recoverTake(s: Song): Pair<Song, Int>? {
        val m = repo.readRecording(s.id) ?: return null
        repo.clearRecording(s.id)
        return try {
            val id = m.getString("id")
            if (s.clips.any { it.fileId == id }) return null
            val buf = audio.get(s.id, id) ?: return null
            val frames = buf.capacity().toLong()
            val skip = m.optLong("skip", 0L).coerceIn(0L, frames)
            if (frames - skip < SR / 2) return null
            val track = m.getInt("track").coerceIn(0, TRACKS - 1)
            repo.savePeaks(s.id, id, app.demotape.audio.PeakBuilder.fromSamples(buf))
            val clip = Clip(id, track, m.getLong("from"), 0L, frames - skip, System.currentTimeMillis(), m.optString("device", ""), skip)
            val n = s.copy(clips = s.clips + clip)
            repo.save(n)
            n to track
        } catch (e: Exception) {
            null
        }
    }

    private suspend fun openSongNow(id: String) {
        var recovered: Int? = null
        val loaded = withContext(Dispatchers.IO) {
            val s0 = repo.load(id) ?: return@withContext null
            val r = recoverTake(s0)
            val s = r?.first ?: s0
            recovered = r?.second
            repo.cleanup(s)
            val pk = HashMap<String, ByteArray>()
            for (c in s.clips) {
                if (pk.containsKey(c.audioId)) continue
                val buf = audio.get(s.id, c.audioId)
                val p = repo.loadPeaks(s.id, c.audioId)
                    ?: buf?.let { b ->
                        // Takes from before the new waveform style: analyze them once.
                        app.demotape.audio.PeakBuilder.fromSamples(b).also { repo.savePeaks(s.id, c.audioId, it) }
                    }
                if (p != null) pk[c.audioId] = p
            }
            s to pk
        } ?: return
        peaks.clear()
        peaks.putAll(loaded.second)
        playhead.value = 0L
        // Start ready to record on the first empty track (track 1 for a new song).
        armed.value = (0 until TRACKS).firstOrNull { !loaded.first.hasAudio(it) } ?: -1
        if (armed.value >= 0 && micAllowed()) engine.openInput()
        lastTake.value = null
        nudge.value = null
        source = SongSource(loaded.first, audio).also { it.metronome = true }
        syncLoop(loaded.first)
        clearHistory()
        savedState = loaded.first
        newThisSession = false
        unsaved.value = false
        song.value = loaded.first
        recovered?.let { msg("Recovered an unfinished take on track ${it + 1}") }
    }

    fun closeSong() = launchT {
        if (take != null) stopTakeLocked()
        videoMode.value = false
        video.unbind()
        nudge.value = null
        engine.stopPlayback()
        engine.closeInput()
        armed.value = -1
        song.value?.let { s ->
            saveJob?.cancel()
            withContext(Dispatchers.IO) {
                if (s.isBlank) {
                    // Nothing recorded and no notes: don't keep an empty song around.
                    repo.delete(s.id)
                } else if (saveSafely(s)) {
                    try {
                        repo.cleanup(s)
                    } catch (_: Exception) {
                    }
                }
            }
        }
        clearHistory()
        savedState = null
        unsaved.value = false
        stopTimer()
        song.value = null
        source = null
        audio.clear()
        peaks.clear()
        songs.value = withContext(Dispatchers.IO) { repo.list() }
    }

    fun renameSong(id: String, name: String) = viewModelScope.launch {
        val n = name.trim().ifEmpty { return@launch }
        if (song.value?.id == id) {
            updateSong { it.copy(name = n) }
        } else {
            withContext(Dispatchers.IO) { repo.load(id)?.let { repo.save(it.copy(name = n)) } }
        }
        songs.value = withContext(Dispatchers.IO) { repo.list() }.map { if (it.id == id) it.copy(name = n) else it }
    }

    fun deleteSong(id: String) = launchT {
        if (previewing.value == id) stopPreviewNow()
        if (song.value?.id == id) {
            engine.stopPlayback()
            engine.closeInput()
            saveJob?.cancel()
            song.value = null
            source = null
            audio.clear()
        }
        withContext(Dispatchers.IO) { repo.delete(id) }
        songs.value = withContext(Dispatchers.IO) { repo.list() }
    }

    // ------------------------------------------------------------ transport

    fun togglePlay() = launchT {
        if (take != null) {
            stopTakeLocked()
            return@launchT
        }
        if (engine.playing.value) {
            engine.stopPlayback()
            // While lining up, stopping returns to where play started so the same bit can be replayed.
            playhead.value = if (nudge.value != null) lastPlayFrom else engine.position.value
        } else {
            startPlaybackLocked(playhead.value)
        }
    }

    private suspend fun startPlaybackLocked(fromIn: Long) {
        val s = song.value ?: return
        val src = source ?: return
        val len = s.length
        val looping = s.loopOn && s.hasLoop
        val from = when {
            looping && fromIn >= s.loopEnd -> s.loopStart
            !looping && len > 0 && fromIn >= len - SR / 10 -> 0L
            else -> fromIn.coerceAtLeast(0L)
        }
        src.silentTrack = -1
        playhead.value = from
        lastPlayFrom = from
        takeFocus()
        val p = engine.play(src, from, loops = true, stopAt = playUntil(s))
        endWatch?.cancel()
        endWatch = viewModelScope.launch {
            p.done.await()
            if (p.endedNaturally) playhead.value = from
        }
    }

    /**
     * Where playback stops by itself: the end of the recording, unless the click or drums are on
     * (or nothing's recorded yet), in which case it keeps going so you can practice or write on.
     */
    private fun playUntil(s: Song): Long =
        if (s.length > 0 && !s.click && !s.drumsOn) s.length else -1L

    fun seek(frame: Long) = launchT {
        if (take != null) return@launchT
        val f = frame.coerceAtLeast(0L)
        if (engine.playing.value) {
            engine.stopPlayback()
            playhead.value = f
            startPlaybackLocked(f)
        } else {
            playhead.value = f
        }
    }

    fun toStart() = seek(0L)

    // ------------------------------------------------------------ recording

    private fun micAllowed() = androidx.core.content.ContextCompat.checkSelfPermission(
        ctx, android.Manifest.permission.RECORD_AUDIO,
    ) == android.content.pm.PackageManager.PERMISSION_GRANTED

    /** Opens the mic for the armed track once permission is there. */
    fun openArmedInput() {
        if (armed.value >= 0 && song.value != null && micAllowed()) engine.openInput()
    }

    fun toggleArm(t: Int) {
        if (take != null || nudge.value != null || cal.value != null) return
        if (armed.value == t) {
            armed.value = -1
            engine.closeInput()
        } else {
            armed.value = t
            engine.openInput()
        }
    }

    fun recordPressed() = launchT {
        if (take != null) {
            stopTakeLocked()
            return@launchT
        }
        if (nudge.value != null) closeNudgeLocked(nudge.value?.remember == true)
        val s = song.value ?: return@launchT
        var t = armed.value
        if (t < 0) {
            t = (0 until TRACKS).firstOrNull { !s.hasAudio(it) } ?: run {
                msg("Tap a track number to choose which track to record on")
                return@launchT
            }
            armed.value = t
            engine.openInput()
        }
        val dev = outputs.current.value
        // Sync only matters when there's something to line up with.
        val needsSync = s.clips.isNotEmpty() || s.click || s.drumsOn
        if (needsSync && dev.kind == OutputKind.BLUETOOTH && sync.get(dev.key) == null) {
            syncPrompt.value = dev
            return@launchT
        }
        startTakeLocked(t)
    }

    fun skipSync() {
        val dev = syncPrompt.value ?: return
        syncPrompt.value = null
        sync.put(dev.key, SyncInfo(0L, 0, synced = false))
        val t = armed.value
        if (t >= 0) launchT { startTakeLocked(t) }
    }

    fun syncFromPrompt() {
        syncPrompt.value = null
        cal.value = CalState.Intro(armed.value.takeIf { it >= 0 })
    }

    fun dismissSyncPrompt() {
        syncPrompt.value = null
    }

    private suspend fun startTakeLocked(t: Int) {
        val s = song.value ?: return
        val src = source ?: return
        if (spaceLeft() < 60L * 1024 * 1024) {
            msg("Your phone is almost out of space. Free some up to record.")
            return
        }
        takeFocus()
        nudge.value = null
        lastTake.value = null
        engine.openInput()
        engine.awaitInput()?.let {
            msg("Couldn't start the microphone: $it")
            return
        }
        val id = newId()
        val file = repo.clipFile(s.id, id).also { it.parentFile?.mkdirs() }
        val sink = FileSink(file)

        // Already playing: punch in right where playback is, without stopping.
        if (engine.playing.value) {
            val from = engine.position.value.coerceAtLeast(0L)
            src.silentTrack = t
            src.countInUntil = Long.MIN_VALUE
            val p = engine.punchIn(sink)
            if (p != null) {
                endWatch?.cancel()
                val k = p.heardK
                take = TakeCtx(id, t, from, p.from, k, k, sink, p, outputs.current.value.key)
                countInTo.value = null
                armed.value = t
                recordingTrack.value = t
                startFilming(take!!)
                startLive(take!!)
                return
            }
            src.silentTrack = -1
        }

        engine.stopPlayback()
        src.silentTrack = t
        val looping = s.loopOn && s.hasLoop
        val from = playhead.value.coerceAtLeast(0L).let { if (looping && it >= s.loopEnd) s.loopStart else it }
        // With the metronome on, playback starts a bar early for a count-in.
        val bar = if (s.click && s.countIn)
            Math.round(Metronome.beatLength(s.bpm) * s.beatsPerBar) else 0L
        val playFrom = from - bar
        src.countInUntil = if (bar > 0) from else Long.MIN_VALUE
        val dev = outputs.current.value
        val p = engine.startTake(src, playFrom, sink, loops = looping) ?: run {
            sink.finish()
            file.delete()
            src.silentTrack = -1
            src.countInUntil = Long.MIN_VALUE
            msg("Couldn't start recording")
            return
        }
        p.latencyHint = outputLatencyGuess(dev)
        take = TakeCtx(id, t, from, playFrom, from - playFrom, 0L, sink, p, dev.key)
        countInTo.value = if (bar > 0) from else null
        armed.value = t
        recordingTrack.value = t
        startFilming(take!!)
        startLive(take!!)
    }

    /** Remembers the take in progress, so it can be recovered if the app dies mid-take. */
    private fun markTake(tk: TakeCtx) {
        val s = song.value ?: return
        try {
            repo.markRecording(
                s.id,
                org.json.JSONObject()
                    .put("id", tk.id).put("track", tk.track).put("from", tk.from)
                    .put("skip", (tk.kRec - tk.kCap).coerceAtLeast(0L)).put("device", tk.device),
            )
        } catch (_: Exception) {
        }
    }

    private fun startFilming(tk: TakeCtx) {
        markTake(tk)
        val s = song.value ?: return
        if (videoMode.value) tk.filming = video.start(repo.videoFile(s.id, tk.id))
    }

    fun setVideoMode(on: Boolean) {
        if (take != null) return
        videoMode.value = on
        if (!on) video.unbind()
    }

    fun videoFile(c: Clip): File = repo.videoFile(song.value?.id ?: "", c.fileId)

    /** Shows the waveform being recorded; when looping, just the current pass. */
    /** Delay between capturing and hearing (linear frames), per headphones, from the last take. */
    private val roundTrip = HashMap<String, Long>()

    /**
     * About how late these headphones play (nanoseconds): from the last take or the sync check
     * when there is one (the mic's own share of the round trip is small), otherwise a typical
     * value for Bluetooth or for wired and the speaker.
     */
    private fun outputLatencyGuess(dev: app.demotape.data.OutputDevice): Long {
        val rt = roundTrip[dev.key] ?: sync.get(dev.key)?.takeIf { it.synced }?.let { it.delayMs * SR / 1000L }
        val frames = rt?.let { (it - SR * 15 / 1000).coerceAtLeast(0L) }
            ?: if (dev.kind == OutputKind.BLUETOOTH) SR * 200L / 1000 else SR * 30L / 1000
        return frames * 1_000_000_000L / SR
    }

    private fun startLive(tk: TakeCtx) {
        liveJob?.cancel()
        val hop = app.demotape.audio.PEAK_HOP
        val extra = sync.get(tk.device)?.offset ?: 0L
        var est: Long? = null
        // The delay from the last take with these headphones, or from their sync check.
        val known = roundTrip[tk.device]
            ?: sync.get(tk.device)?.takeIf { it.synced }?.let { it.delayMs * SR / 1000L }
        var spaceAt = 0L
        var lowSpace = false
        liveJob = viewModelScope.launch {
            while (isActive) {
                // Draw the take where it will actually land: the same timing alignment used when
                // the take is saved, worked out live.
                val sf = tk.sink.startFrame
                // Recent timing only, so this stays cheap during long takes. The first few
                // readings after the audio wakes up are unreliable, so wait for a handful.
                val pp = tk.player.recentPairs(120)
                val ip = engine.recentInputPairs(120)
                val dk = if (pp.size >= 6 && ip.size >= 6) {
                    AudioEngine.alignment(pp, ip, tk.player.startNanos)
                } else null
                if (dk != null && sf >= 0) {
                    // Follow the live estimate as it sharpens (it uses more timing as the take
                    // goes on). Only changes under 2 ms are ignored, so it doesn't twitch.
                    val k = sf + dk - extra
                    if (est == null || abs(k - est!!) > 96) est = k
                }
                // Until the timing is known, the take grows with the playhead and its waveform
                // appears once it can be drawn in the right place (instead of jumping there).
                val kFirst = est ?: known?.let { tk.kCap - it }
                if (kFirst == null) {
                    val segs0 = tk.player.segments()
                    val cur0 = segs0.lastOrNull { it[0] <= tk.player.heardK } ?: longArrayOf(0L, tk.playFrom)
                    val k0 = maxOf(cur0[0], tk.kRec)
                    liveTake.value = LiveTake(tk.track, cur0[1] + (k0 - cur0[0]), ByteArray(0))
                    delay(33)
                    continue
                }
                val all = tk.sink.peaks.snapshot()
                val segs = tk.player.segments()
                val hk = tk.player.heardK
                val cur = segs.lastOrNull { it[0] <= hk } ?: longArrayOf(0L, tk.playFrom)
                val begin = maxOf(cur[0], tk.kRec, kFirst)
                val hopIdx = ((begin - kFirst) / hop).toInt().coerceAtLeast(0)
                val offset = (hopIdx * 2).coerceIn(0, all.size)
                val pos = cur[1] + (kFirst + hopIdx.toLong() * hop - cur[0])
                liveTake.value = LiveTake(tk.track, pos, all.copyOfRange(offset, all.size))
                // Safety: stop cleanly (keeping the take) if the phone fills up or the mic dies.
                // (Free space is looked up about once a second; it's a system call.)
                val nowMs = android.os.SystemClock.uptimeMillis()
                if (nowMs - spaceAt > 1000) {
                    spaceAt = nowMs
                    lowSpace = spaceLeft() < 25L * 1024 * 1024
                }
                val problem = when {
                    tk.sink.error || lowSpace -> "Phone storage is full. Recording stopped, take kept."
                    engine.inputFailure != null -> "The microphone stopped. Take kept."
                    else -> null
                }
                if (problem != null) {
                    interrupt(problem)
                    break
                }
                delay(16)
            }
        }
    }

    /**
     * The record button while recording: punch out. Playback keeps going when another track has
     * audio under the playhead, so you can punch in again. The play/stop button stops everything.
     */
    fun stopRecording() = launchT {
        val s = song.value ?: return@launchT
        val tk = take ?: return@launchT
        // Keep rolling only if another track has audio right under the playhead, so you can punch
        // back in. Otherwise (a first take, even with the click or drums on) stop.
        val pos = engine.position.value
        val keep = s.visibleClips.any { it.track != tk.track && s.audible(it.track) && pos >= it.pos && pos < it.end }
        stopTakeLocked(keepPlaying = keep)
    }

    private suspend fun stopTakeLocked(keepPlaying: Boolean = false) {
        val tk = take ?: return
        take = null
        liveJob?.cancel()
        song.value?.let { s -> withContext(Dispatchers.IO) { repo.clearRecording(s.id) } }
        val recPairs = engine.detachSink()
        if (keepPlaying && engine.playing.value) {
            tk.player.stopCollecting()
        } else {
            engine.stopPlayback()
        }
        val vidStart = if (tk.filming) video.stop() else null
        val playPairs = tk.player.pairs()
        recordingTrack.value = -1
        liveTake.value = null
        countInTo.value = null
        source?.silentTrack = -1
        source?.countInUntil = Long.MIN_VALUE
        val s = song.value ?: return
        val discard: suspend () -> Unit = {
            withContext(Dispatchers.IO) { repo.deleteClip(s.id, tk.id) }
            msg("Take was too short")
            playhead.value = tk.from
        }
        if (tk.sink.startFrame < 0) {
            discard()
            return
        }
        // Linear playback frame k for recorded frame r: k = r + dk. The player's segments map
        // linear frames to song frames (one segment per pass when looping).
        val dk = AudioEngine.alignment(playPairs, recPairs, tk.player.startNanos)
            ?: (0L - tk.sink.startFrame)
        val extra = sync.get(tk.device)?.offset ?: 0L
        val rFirst = tk.sink.startFrame
        val kFirst = rFirst + dk - extra
        roundTrip[tk.device] = tk.kCap - kFirst
        val kEnd = kFirst + tk.sink.frames
        val segs = tk.player.segments().ifEmpty { listOf(longArrayOf(0L, tk.playFrom)) }
        val now = System.currentTimeMillis()
        data class Piece(val songStart: Long, val length: Long, val skip: Long, val segLen: Long, val k: Long)
        val pieces = ArrayList<Piece>()
        for (i in segs.indices) {
            val segStart = segs[i][0]
            val segEnd = if (i + 1 < segs.size) segs[i + 1][0] else Long.MAX_VALUE
            // The take begins exactly where record was pressed; count-in and pre-roll audio is
            // skipped, so punching in never eats into what came before.
            val ks = maxOf(segStart, tk.kRec, kFirst)
            val ke = minOf(segEnd, kEnd)
            if (ke - ks < SR / 4) continue
            pieces += Piece(segs[i][1] + (ks - segStart), ke - ks, ks - kFirst, segEnd - segStart, ks)
        }
        if (pieces.isEmpty()) {
            discard()
            return
        }
        // Video: the playback frame being heard when its first frame was filmed.
        val kVid: Long? = vidStart?.let { t ->
            val pp = playPairs.filter { it.real }.ifEmpty { playPairs }
            pp.minByOrNull { abs(it.nanos - t) }?.let { p -> p.frame + (t - p.nanos) * SR / 1_000_000_000L }
        }
        if (tk.filming && kVid == null) withContext(Dispatchers.IO) { repo.videoFile(s.id, tk.id).delete() }
        val pk = tk.sink.peaks.snapshot()
        withContext(Dispatchers.IO) {
            // (If the waveform can't be written, it's rebuilt from the audio next time.)
            try {
                repo.savePeaks(s.id, tk.id, pk)
            } catch (_: Exception) {
            }
            audio.get(s.id, tk.id)
        }
        peaks[tk.id] = pk

        val clips: List<Clip>
        if (pieces.size == 1) {
            val pc = pieces[0]
            clips = listOf(
                Clip(
                    tk.id, tk.track, pc.songStart, 0L, pc.length, now, tk.device, pc.skip,
                    video = kVid != null, videoOffset = if (kVid != null) pc.k - kVid else 0L,
                )
            )
        } else {
            // Loop passes: keep them all, show the newest complete one.
            val shown = pieces.indices.lastOrNull { pieces[it].length >= pieces[it].segLen * 9 / 10 }
                ?: pieces.lastIndex
            clips = pieces.mapIndexed { i, pc ->
                Clip(
                    id = newId(), track = tk.track, start = pc.songStart, nudge = 0L, length = pc.length,
                    created = now, device = tk.device, skip = pc.skip,
                    file = tk.id, group = tk.id, pass = i, hidden = i != shown,
                    video = kVid != null, videoOffset = if (kVid != null) pc.k - kVid else 0L,
                )
            }
        }
        // Offer "Line up" on the song's first overdub (after that the headphones are dialed in),
        // and always after a loop recording so a different pass can be picked right away.
        val overdub = s.clips.any { it.track != tk.track }
        val earlierOverdub = s.clips.any { c -> s.clips.any { o -> o.track != c.track && o.created < c.created } }
        updateSong { it.copy(clips = it.clips + clips) }
        val visible = clips.first { !it.hidden }
        if (clips.size > 1 || (overdub && !earlierOverdub)) lastTake.value = visible.id
        playhead.value = tk.from
        if (keepPlaying && engine.playing.value) {
            // Still rolling: stop at the end of the song like normal playback, then return
            // to where the take started.
            lastPlayFrom = tk.from
            val p = tk.player
            p.stopAt = playUntil(song.value ?: s)
            endWatch?.cancel()
            endWatch = viewModelScope.launch {
                p.done.await()
                if (p.endedNaturally) playhead.value = tk.from
            }
        }
    }

    fun deleteClip(id: String) = launchT {
        val c = song.value?.clips?.find { it.id == id } ?: return@launchT
        removeClipsLocked(listOf(c))
    }

    fun clearTrack(t: Int) = launchT {
        val cs = song.value?.clips?.filter { it.track == t } ?: return@launchT
        if (cs.isNotEmpty()) removeClipsLocked(cs)
    }

    private suspend fun removeClipsLocked(cs: List<Clip>) {
        val ids = cs.map { it.id }.toSet()
        if (nudge.value?.clipId in ids) closeNudgeLocked(false)
        updateSong { s ->
            var left = s.clips.filter { c -> c.id !in ids }
            // If the shown pass of a loop recording was deleted, show the newest remaining one.
            for (g in cs.map { it.group }.filter { it.isNotEmpty() }.toSet()) {
                val rest = left.filter { it.group == g }
                if (rest.isNotEmpty() && rest.all { it.hidden }) {
                    val keep = rest.maxBy { it.pass }.id
                    left = left.map { if (it.id == keep) it.copy(hidden = false) else it }
                }
            }
            s.copy(clips = left)
        }
        // The audio stays on disk until the song is closed, so undo can bring the take back.
        if (lastTake.value in ids) lastTake.value = null
    }

    /** Sets a take's volume (all passes of a loop recording together). */
    /** Sets a take's note (its own notes page). Each pass of a loop recording has its own. */
    fun setTakeNote(id: String, text: String) {
        if (song.value?.clips?.find { it.id == id }?.note == text) return
        updateSong { s -> s.copy(clips = s.clips.map { if (it.id == id) it.copy(note = text) else it }) }
    }

    fun setTakeGain(id: String, db: Float) {
        val c = song.value?.clips?.find { it.id == id } ?: return
        val v = db.coerceIn(-12f, 24f)
        updateSong { s ->
            s.copy(clips = s.clips.map {
                if (it.id == id || (c.group.isNotEmpty() && it.group == c.group)) it.copy(gainDb = v) else it
            })
        }
    }

    /** Raises a take until its loudest moment sits just under full level. */
    fun boostTake(id: String) = viewModelScope.launch {
        val s = song.value ?: return@launch
        val c = s.clips.find { it.id == id } ?: return@launch
        val parts = if (c.group.isEmpty()) listOf(c) else s.passes(c.group)
        val peak = withContext(Dispatchers.Default) {
            val buf = audio.get(s.id, c.audioId) ?: return@withContext 0
            var m = 1
            for (p in parts) {
                val a = p.skip.toInt().coerceAtLeast(0)
                val b = minOf(buf.capacity().toLong(), p.skip + p.length).toInt()
                for (i in a until b) {
                    val v = kotlin.math.abs(buf.get(i).toInt())
                    if (v > m) m = v
                }
            }
            m
        }
        if (peak <= 1) return@launch
        val db = (20 * kotlin.math.log10(0.89 * 32767 / peak)).toFloat()
        setTakeGain(id, (db * 2).toInt() / 2f)
    }

    /** Turns a take's video a quarter turn clockwise (all passes of a loop take together). */
    fun rotateVideo(id: String) {
        val c = song.value?.clips?.find { it.id == id } ?: return
        val r = (c.videoRotation + 90) % 360
        updateSong { s ->
            s.copy(clips = s.clips.map {
                if (it.id == id || (c.group.isNotEmpty() && it.group == c.group)) it.copy(videoRotation = r) else it
            })
        }
    }

    /** Clean-up (noise reduction, clicks & bumps) is working on a take. */
    val denoising = MutableStateFlow(false)

    /** Sets a take's noise reduction (0 off, 1 light, 2 medium, 3 strong). */
    fun setDenoise(id: String, level: Int) = setCleanup(id) { it.copy(denoise = level) }

    /** Turns "Fix clicks & bumps" on or off for a take. */
    fun setDeclick(id: String, on: Boolean) = setCleanup(id) { it.copy(declick = on) }

    /**
     * Changes a take's clean-up. The cleaned audio is made once and kept beside the recording
     * (clicks fixed first, then noise reduced), so switching back and forth is instant after
     * that, the original is never touched, and undo works as usual.
     */
    private fun setCleanup(id: String, f: (Clip) -> Clip) = viewModelScope.launch {
        val s = song.value ?: return@launch
        val c = s.clips.find { it.id == id } ?: return@launch
        val nc = f(c)
        if (nc == c || denoising.value) return@launch
        val out = nc.audioId
        if (out !in peaks) {
            denoising.value = true
            val made: ByteArray? = withContext(Dispatchers.Default) {
                try {
                    prepareCleanup(s.id, c.fileId, nc.declick, nc.denoise)
                } catch (e: Throwable) {
                    null
                }
            }
            denoising.value = false
            if (made == null) {
                msg("Couldn't clean up that take")
                return@launch
            }
            peaks[out] = made
        }
        updateSong { so ->
            so.copy(clips = so.clips.map {
                // All passes of a loop take share one recording, so they change together.
                if (it.id == id || (c.group.isNotEmpty() && it.group == c.group)) {
                    it.copy(declick = nc.declick, denoise = nc.denoise)
                } else it
            })
        }
    }

    /** Makes (or finds) the cleaned audio for these settings; returns its waveform. */
    private fun prepareCleanup(songId: String, fileId: String, declick: Boolean, denoise: Int): ByteArray? {
        var cur = fileId
        fun step(next: String, work: (java.nio.ShortBuffer) -> ShortArray) {
            if (!repo.clipFile(songId, next).exists()) {
                val src = audio.get(songId, cur) ?: throw IllegalStateException("no audio")
                val pcm = work(src)
                val f = repo.clipFile(songId, next)
                val tmp = java.io.File(f.parentFile, "$next.tmp")
                // Written in small pieces (16-bit little-endian), not copied whole first.
                java.io.BufferedOutputStream(java.io.FileOutputStream(tmp), 1 shl 16).use { o ->
                    val b = ByteArray(8192)
                    var i = 0
                    while (i < pcm.size) {
                        val k = minOf(4096, pcm.size - i)
                        for (j in 0 until k) {
                            val v = pcm[i + j].toInt()
                            b[2 * j] = v.toByte()
                            b[2 * j + 1] = (v shr 8).toByte()
                        }
                        o.write(b, 0, 2 * k)
                        i += k
                    }
                }
                tmp.renameTo(f)
                repo.savePeaks(songId, next, app.demotape.audio.PeakBuilder.fromSamples(java.nio.ShortBuffer.wrap(pcm)))
            }
            cur = next
        }
        if (declick) step(cur + "dc") { app.demotape.audio.Declicker.process(it) }
        if (denoise in 1..3) {
            val strength = app.demotape.audio.NoiseReducer.Strength.values()[denoise - 1]
            step(cur + "nr$denoise") { app.demotape.audio.NoiseReducer.process(it, strength) }
        }
        return repo.loadPeaks(songId, cur)
    }

    /** Hides or shows a take's video on playback (all passes of a loop recording together). */
    fun toggleVideoHidden(id: String) {
        val c = song.value?.clips?.find { it.id == id } ?: return
        val hide = !c.videoHidden
        updateSong { s ->
            s.copy(clips = s.clips.map {
                if (it.id == id || (c.group.isNotEmpty() && it.group == c.group)) it.copy(videoHidden = hide) else it
            })
        }
    }

    /** Shows one pass of a loop recording and hides the others. */
    fun selectPass(id: String) {
        val c = song.value?.clips?.find { it.id == id } ?: return
        if (c.group.isEmpty()) return
        updateSong { s ->
            s.copy(clips = s.clips.map { if (it.group == c.group) it.copy(hidden = it.id != id) else it })
        }
        if (lastTake.value != null) lastTake.value = id
    }

    fun dismissTake() {
        lastTake.value = null
    }

    // ------------------------------------------------------------ mixer

    fun setVolume(t: Int, v: Float) = updateSong { s ->
        s.copy(tracks = s.tracks.mapIndexed { i, ts -> if (i == t) ts.copy(volume = v) else ts })
    }

    fun setTrack(t: Int, f: (app.demotape.data.TrackState) -> app.demotape.data.TrackState) = updateSong { s ->
        s.copy(tracks = s.tracks.mapIndexed { i, ts -> if (i == t) f(ts) else ts })
    }

    fun toggleSolo(t: Int) = setTrack(t) { it.copy(solo = !it.solo) }

    fun toggleMute(t: Int) = updateSong { s ->
        s.copy(tracks = s.tracks.mapIndexed { i, ts -> if (i == t) ts.copy(muted = !ts.muted) else ts })
    }

    // ------------------------------------------------------------ tuner

    fun openTuner() = viewModelScope.launch {
        if (!micAllowed()) return@launch
        engine.openInput()
        tuner.start(viewModelScope)
        tunerOpen.value = true
    }

    fun closeTuner() {
        tuner.stop()
        tunerOpen.value = false
        if (armed.value < 0 && take == null && cal.value == null) engine.closeInput()
    }

    fun setA4(hz: Float) {
        val v = hz.coerceIn(415f, 466f)
        tuner.a4 = v
        tunerA4.value = v
        ctx.getSharedPreferences("tuner", 0).edit().putFloat("a4", v).apply()
    }

    // ------------------------------------------------------------ loop

    /**
     * Turns looping on or off. With no loop yet, loops what's on screen ([viewStart]..[viewEnd]),
     * snapped to bars when the metronome is on.
     */
    fun toggleLoop(viewStart: Long, viewEnd: Long) {
        val s = song.value ?: return
        if (s.loopOn) {
            updateSong { it.copy(loopOn = false) }
            return
        }
        if (s.hasLoop) {
            updateSong { it.copy(loopOn = true) }
            return
        }
        val span = (viewEnd - viewStart).coerceAtLeast(SR.toLong())
        var a = viewStart + span / 10
        var b = viewEnd - span / 10
        if (s.gridOn) {
            val bar = Metronome.beatLength(s.bpm) * s.beatsPerBar
            a = Math.round(Math.floor(a / bar) * bar)
            b = Math.round(Math.ceil(b / bar) * bar).coerceAtLeast(a + Math.round(bar))
        }
        updateSong { it.copy(loopOn = true, loopStart = a.coerceAtLeast(0L), loopEnd = b) }
    }

    fun setLoopRange(start: Long, end: Long) {
        if (end - start < SR / 4) return
        updateSong(save = false) { it.copy(loopStart = start.coerceAtLeast(0L), loopEnd = end) }
    }

    fun saveSoon() {
        song.value?.let { scheduleSave(it) }
    }

    // ------------------------------------------------------------ markers

    /** Drops a marker at [frame], named A, B, C… until you pick a name. Returns its id. */
    fun addMarker(frame: Long): String? {
        val s = song.value ?: return null
        val used = s.markers.map { it.name }.toSet()
        val name = ('A'..'Z').map { it.toString() }.firstOrNull { it !in used } ?: "Marker"
        val m = app.demotape.data.Marker(UUID.randomUUID().toString().take(8), frame.coerceAtLeast(0L), name)
        updateSong { it.copy(markers = (it.markers + m).sortedBy { x -> x.frame }) }
        return m.id
    }

    fun renameMarker(id: String, name: String) = updateSong { s ->
        s.copy(markers = s.markers.map { if (it.id == id) it.copy(name = name.trim().take(24)) else it })
    }

    /** While dragging: not saved until [saveSoon]. */
    fun moveMarker(id: String, frame: Long) = updateSong(save = false) { s ->
        s.copy(markers = s.markers.map { if (it.id == id) it.copy(frame = frame.coerceAtLeast(0L)) else it }.sortedBy { it.frame })
    }

    fun deleteMarker(id: String) = updateSong { s -> s.copy(markers = s.markers.filter { it.id != id }) }

    /** Loops from a marker to the next one (or to the end of the song, at least a few bars). */
    fun loopSection(id: String) {
        val s = song.value ?: return
        val m = s.markers.find { it.id == id } ?: return
        val next = s.markers.filter { it.frame > m.frame }.minOfOrNull { it.frame }
        val minLen = if (s.gridOn) Math.round(Metronome.beatLength(s.bpm) * s.beatsPerBar * 4) else SR * 8L
        val end = next ?: maxOf(s.length, m.frame + minLen)
        if (end - m.frame < SR / 4) return
        updateSong { it.copy(loopOn = true, loopStart = m.frame, loopEnd = end) }
        seek(m.frame)
    }

    // ------------------------------------------------------------ notes

    fun setNotes(text: String) = updateSong { it.copy(notes = text) }

    fun toggleGrid() = updateSong { it.copy(grid = !it.grid) }

    // ------------------------------------------------------------ bounce

    /**
     * Mixes everything you hear into one new take on [dest]. The source tracks are muted, not
     * deleted, so it sounds the same and they can be cleared when you need the room. One undo
     * puts it all back.
     */
    fun bounce(dest: Int, withDrums: Boolean) = launchT {
        if (take != null) return@launchT
        val s = song.value ?: return@launchT
        val sources = (0 until TRACKS).filter { t -> s.audible(t) && s.visibleClips.any { it.track == t } }
        val drums = withDrums && s.drumsOn && s.hasDrumPattern
        if (sources.isEmpty() && !drums) {
            msg("Nothing to bounce")
            return@launchT
        }
        if (nudge.value != null) closeNudgeLocked(false)
        engine.stopPlayback()
        busy.value = "Bouncing…"
        try {
            val id = newId()
            val file = repo.clipFile(s.id, id).also { it.parentFile?.mkdirs() }
            val (start, len, pk) = withContext(Dispatchers.Default) { Exporter.bounce(s, audio, drums, file) }
            if (len < SR / 4) {
                file.delete()
                msg("Nothing to bounce")
                return@launchT
            }
            withContext(Dispatchers.IO) {
                repo.savePeaks(s.id, id, pk)
                audio.get(s.id, id)
            }
            peaks[id] = pk
            val clip = Clip(id, dest, start, 0L, len, System.currentTimeMillis(), "", 0L)
            val cleared = sources.filter { it != dest }
            updateSong { so ->
                so.copy(
                    // The bounce replaces whatever was on the destination track, and the tracks
                    // that went into it are cleared for new parts. Their audio stays on disk
                    // until the song is closed, so undo brings them back.
                    clips = so.clips.filter { it.track != dest && it.track !in cleared } + clip,
                    tracks = so.tracks.mapIndexed { i, ts ->
                        when {
                            i == dest -> app.demotape.data.TrackState(name = ts.name.ifBlank { "Bounce" })
                            i in cleared -> app.demotape.data.TrackState()
                            else -> ts.copy(solo = false)
                        }
                    },
                    drumsOn = if (drums) false else so.drumsOn,
                )
            }
            if (song.value?.clips?.none { it.id == lastTake.value } == true) lastTake.value = null
            msg(
                "Bounced to track ${dest + 1}" +
                    (if (cleared.isNotEmpty()) ". Cleared ${cleared.joinToString(", ") { "${it + 1}" }}" else "") +
                    (if (drums) ", drums off" else "")
            )
        } catch (e: Exception) {
            msg("Bounce failed: ${e.message}")
        } finally {
            busy.value = null
        }
    }

    fun setTrackName(t: Int, name: String) = setTrack(t) { it.copy(name = name.take(16)) }

    // ------------------------------------------------------------ drums

    fun setDrums(f: (Song) -> Song) = updateSong { f(it) }

    val patternLibrary = PatternLibrary(app)

    /** Saves the song's drum pattern to the library, for any song. */
    fun savePattern(name: String) {
        val s = song.value ?: return
        val n = name.trim().ifEmpty { return }
        if (!s.hasDrumPattern) return
        val spb = Drums.stepsPerBar(s)
        patternLibrary.save(
            app.demotape.data.SavedPattern(
                name = n,
                rows = List(Drums.VOICES) { v -> (s.drumRows.getOrNull(v) ?: "").padEnd(spb * s.drumBars, '.').take(spb * s.drumBars) },
                bars = s.drumBars,
                stepsPerBar = spb,
                swing = s.drumSwing,
            )
        )
        msg("Saved “$n”")
    }

    fun deletePattern(name: String) = patternLibrary.delete(name)

    /** Uses a saved pattern in this song, fitting each bar to the song's beats per bar. */
    fun useSavedPattern(p: app.demotape.data.SavedPattern) = updateSong { s ->
        val spb = Drums.stepsPerBar(s)
        val rows = List(Drums.VOICES) { v ->
            val src = p.rows.getOrNull(v) ?: ""
            val sb = StringBuilder()
            for (b in 0 until p.bars) {
                val bar = src.drop(b * p.stepsPerBar).take(p.stepsPerBar)
                sb.append(bar.padEnd(spb, '.').take(spb))
            }
            sb.toString().padEnd(Drums.MAX_STEPS, '.').take(Drums.MAX_STEPS)
        }
        s.copy(drumRows = rows, drumBars = p.bars, drumSwing = p.swing, drumsOn = true)
    }

    fun toggleDrums() = updateSong { s ->
        if (!s.drumsOn && !s.hasDrumPattern) applyPreset(s, Drums.presets[0].first).copy(drumsOn = true)
        else s.copy(drumsOn = !s.drumsOn)
    }

    fun applyPreset(s: Song, name: String): Song {
        val rows = Drums.presets.firstOrNull { it.first == name }?.second ?: return s
        return s.copy(drumRows = rows.map { Drums.tile(it, s) }, drumSwing = Drums.presetSwing(name))
    }

    // ------------------------------------------------------------ metronome

    fun setMetronome(f: (Song) -> Song) = updateSong { f(it) }

    // ------------------------------------------------------------ nudge

    fun openNudge(id: String) = launchT {
        if (take != null) return@launchT
        val s = song.value ?: return@launchT
        val c = s.clips.find { it.id == id } ?: return@launchT
        if (nudge.value != null) closeNudgeLocked(nudge.value?.remember == true)
        lastTake.value = null
        nudge.value = NudgeState(
            clipId = id,
            track = c.track,
            atOpen = c.nudge,
            remember = c.device.isNotEmpty() && c.device == outputs.current.value.key,
            openStart = c.start, openSkip = c.skip, openLength = c.length, openVideo = c.videoOffset,
        )
    }

    fun nudgeBy(frames: Long) {
        val n = nudge.value ?: return
        updateSong(save = false) { s ->
            s.copy(clips = s.clips.map {
                if (it.id == n.clipId) it.copy(nudge = (it.nudge + frames).coerceIn(-SR * 2L, SR * 2L)) else it
            })
        }
    }

    /**
     * Trims the take being lined up: [edge] 1 moves its start, 2 its end, to song frame [frame].
     * Nothing is deleted; the whole recording stays in the file, so an edge can always come back.
     */
    fun trimTo(edge: Int, frame: Long) {
        val n = nudge.value ?: return
        val s = song.value ?: return
        val c = s.clips.find { it.id == n.clipId } ?: return
        val cap = audio.get(s.id, c.fileId)?.capacity()?.toLong() ?: return
        val minLen = SR / 10L
        val nc = if (edge == 1) {
            val d = (frame - c.pos).coerceIn(-c.skip, c.length - minLen)
            c.copy(start = c.start + d, skip = c.skip + d, length = c.length - d, videoOffset = c.videoOffset + d)
        } else {
            val len = (frame - c.pos).coerceIn(minLen, cap - c.skip)
            c.copy(length = len)
        }
        if (nc != c) updateSong(save = false) { so -> so.copy(clips = so.clips.map { if (it.id == c.id) nc else it }) }
    }

    /** Puts the trim back to how it was when line-up opened. */
    fun undoTrim() {
        val n = nudge.value ?: return
        updateSong { s ->
            s.copy(clips = s.clips.map {
                if (it.id == n.clipId) it.copy(start = n.openStart, skip = n.openSkip, length = n.openLength, videoOffset = n.openVideo)
                else it
            })
        }
    }

    fun resetNudge() {
        val n = nudge.value ?: return
        updateSong(save = false) { s ->
            s.copy(clips = s.clips.map { if (it.id == n.clipId) it.copy(nudge = 0L) else it })
        }
    }

    fun setRemember(b: Boolean) {
        nudge.value = nudge.value?.copy(remember = b)
    }

    fun closeNudge() = launchT { closeNudgeLocked(nudge.value?.remember == true) }

    private suspend fun closeNudgeLocked(remember: Boolean) {
        val n = nudge.value ?: return
        nudge.value = null
        val c = song.value?.clips?.find { it.id == n.clipId }
        if (remember && c != null && c.nudge != n.atOpen && c.device.isNotEmpty()) {
            val delta = c.nudge - n.atOpen
            val old = sync.get(c.device)
            sync.put(
                c.device,
                SyncInfo(
                    offset = (old?.offset ?: 0L) - delta,
                    delayMs = (old?.delayMs ?: 0) - (delta * 1000 / SR).toInt(),
                    synced = true,
                )
            )
        }
        song.value?.let { scheduleSave(it) }
    }

    // ------------------------------------------------------------ sync check

    fun openCalibration() {
        if (take != null) return
        cal.value = CalState.Intro(null)
    }

    fun runCalibration() = launchT {
        val then = cal.value?.thenRecord
        if (nudge.value != null) closeNudgeLocked(false)
        engine.stopPlayback()
        val wasOpen = engine.inputOpen
        engine.openInput()
        engine.awaitInput()?.let {
            cal.value = CalState.Failed("Couldn't start the microphone: $it", then)
            return@launchT
        }
        val clicks = Calibration.clicks()
        cal.value = CalState.Running(clicks, then)
        val r = engine.calibrate(clicks)
        if (!wasOpen && armed.value < 0) engine.closeInput()
        val dev = outputs.current.value
        cal.value = when (r) {
            is Calibration.Result.Ok -> {
                sync.put(dev.key, SyncInfo(r.offset, r.delayMs, synced = true))
                CalState.Done(r.delayMs, then)
            }

            is Calibration.Result.Fail -> CalState.Failed(r.reason, then)
        }
    }

    fun closeCalibration(thenRecord: Boolean) {
        val st = cal.value ?: return
        if (st is CalState.Running) return
        cal.value = null
        val t = st.thenRecord
        if (thenRecord && t != null) launchT { startTakeLocked(t) }
    }

    // ------------------------------------------------------------ export

    enum class ExportKind(val mime: String, val busy: String) {
        M4A("audio/mp4", "Mixing down…"),
        WAV("audio/wav", "Mixing down…"),
        STEMS("application/zip", "Rendering stems…"),
        BACKUP("application/octet-stream", "Packing up the song…"),
    }

    fun export(kind: ExportKind, save: Boolean) = viewModelScope.launch {
        val s = song.value ?: return@launch
        if (s.length <= 0 && kind != ExportKind.BACKUP) return@launch
        busy.value = kind.busy
        try {
            val f = withContext(Dispatchers.Default) {
                when (kind) {
                    ExportKind.M4A -> Exporter.render(ctx, s, audio, Exporter.Format.M4A)
                    ExportKind.WAV -> Exporter.render(ctx, s, audio, Exporter.Format.WAV)
                    ExportKind.STEMS -> Exporter.stems(ctx, s, audio)
                    ExportKind.BACKUP -> {
                        saveJob?.cancel()
                        repo.save(s)
                        Exporter.backupFile(ctx, s).also { out -> out.outputStream().use { repo.exportBackup(s.id, it) } }
                    }
                }
            }
            if (save) {
                withContext(Dispatchers.IO) { Exporter.saveToDownloads(ctx, f, kind.mime) }
                msg("Saved to Downloads/Demo-tape")
            } else {
                val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = kind.mime
                    putExtra(Intent.EXTRA_STREAM, uri)
                    putExtra(Intent.EXTRA_TITLE, f.name)
                    if (kind == ExportKind.M4A || kind == ExportKind.WAV) {
                        putExtra(Intent.EXTRA_SUBJECT, s.name)
                    }
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                ctx.startActivity(
                    Intent.createChooser(send, s.name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        } catch (e: Exception) {
            msg("Export failed: ${e.message}")
        } finally {
            busy.value = null
        }
    }

    /** Imports a .demotape backup and opens it. */
    fun importSong(uri: android.net.Uri) = viewModelScope.launch {
        busy.value = "Importing…"
        val s = try {
            withContext(Dispatchers.IO) {
                ctx.contentResolver.openInputStream(uri)?.use { repo.importBackup(it) }
            }
        } catch (e: Exception) {
            null
        } finally {
            busy.value = null
        }
        if (s == null) {
            msg("That file isn't a Demo-tape song backup")
            return@launch
        }
        songs.value = withContext(Dispatchers.IO) { repo.list() }
        openSongNow(s.id)
        newThisSession = true
    }

    // ------------------------------------------------------------ lifecycle

    fun onBackground() = launchT {
        if (take != null) stopTakeLocked()
        if (engine.playing.value) {
            engine.stopPlayback()
            playhead.value = if (nudge.value != null) lastPlayFrom else engine.position.value
        }
        engine.closeInput()
        song.value?.let { s ->
            saveJob?.cancel()
            withContext(Dispatchers.IO) { saveSafely(s) }
        }
    }

    fun onForegroundTuner() {
        if (tunerOpen.value && micAllowed()) engine.openInput()
    }

    /** The mic was refused: show why it's needed and how to allow it. */
    val micNeeded = MutableStateFlow(false)

    fun onForeground() {
        if (micAllowed()) micNeeded.value = false
        onForegroundTuner()
        if (armed.value >= 0 && song.value != null) engine.openInput()
    }

    override fun onCleared() {
        try {
            ctx.unregisterReceiver(noisy)
        } catch (_: Exception) {
        }
        audioManager.abandonAudioFocusRequest(focusRequest)
        engine.closeInput()
    }
}
