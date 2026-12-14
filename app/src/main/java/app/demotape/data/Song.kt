package app.demotape.data

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

const val TRACKS = 4

/**
 * One recorded take. Its audio lives in clips/<id>.pcm (16-bit mono, 48 kHz).
 * [start] is the song frame where the take's first sample lands after automatic
 * latency compensation; [nudge] is the manual adjustment on top of that.
 * Later takes cover earlier ones on the same track where they overlap (punch-in).
 * [skip] frames at the start of the file are not used (count-in and pre-roll audio).
 */
data class Clip(
    val id: String,
    val track: Int,
    val start: Long,
    val nudge: Long,
    val length: Long,
    val created: Long,
    val device: String,
    val skip: Long = 0L,
    /** Audio file id; several loop passes share one recording. Empty means [id]. */
    val file: String = "",
    /** Loop passes recorded in one go share a group; only one of them is shown at a time. */
    val group: String = "",
    val pass: Int = 0,
    val hidden: Boolean = false,
    /** A silent video was filmed with this take (clips/<file>.mp4). */
    val video: Boolean = false,
    /** Video time, in frames, at this take's first sample (before nudging). */
    val videoOffset: Long = 0L,
    /** The video exists but isn't shown on playback. */
    val videoHidden: Boolean = false,
    /** Extra turn for the video, in degrees (0, 90, 180, 270), set from the take menu. */
    val videoRotation: Int = 0,
    /** Take volume in dB, -12..24. */
    val gainDb: Float = 0f,
    /** Noise reduction: 0 off, 1 light, 2 medium, 3 strong. */
    val denoise: Int = 0,
    /** Clicks and handling bumps fixed. */
    val declick: Boolean = false,
    /** A note about this take ("best chorus", "fix the bend at 1:20"). */
    val note: String = "",
) {
    val gainLin: Float get() = Math.pow(10.0, gainDb / 20.0).toFloat()
    val showsVideo: Boolean get() = video && !videoHidden
    val pos: Long get() = start + nudge
    val end: Long get() = pos + length
    val fileId: String get() = file.ifEmpty { id }

    /**
     * The audio actually played and drawn: the recording itself, or its noise-reduced copy
     * (kept next to it, so turning noise reduction off brings the original straight back).
     */
    val audioId: String get() = fileId + (if (declick) "dc" else "") + (if (denoise in 1..3) "nr$denoise" else "")
}

data class TrackState(
    val volume: Float = 0.8f,
    val muted: Boolean = false,
    /** 6-band EQ, in dB (-12..12), lowest band first. See [app.demotape.audio.GraphicEq]. */
    val eq: List<Float> = app.demotape.audio.GraphicEq.FLAT,
    /** -1 (left) .. 1 (right). */
    val pan: Float = 0f,
    /** Channel trim in dB, -18..18, on top of the fader. */
    val trim: Float = 0f,
    /** Short label, like "Vocal" or "Gtr 2". */
    val name: String = "",
    val solo: Boolean = false,
    /** Tape saturation, 0 (off) to 1 (driven hard). See [app.demotape.audio.Tape]. */
    val tape: Float = 0f,
) {
    val toneOrPan: Boolean get() = eq.any { it != 0f } || pan != 0f || trim != 0f || tape != 0f
}

/** A named spot in the song, like "Verse" or "Chorus". Stays put in time, like takes. */
data class Marker(val id: String, val frame: Long, val name: String)

data class Song(
    val id: String,
    val name: String,
    val created: Long,
    val modified: Long,
    val tracks: List<TrackState> = List(TRACKS) { TrackState() },
    val clips: List<Clip> = emptyList(),
    val bpm: Int = 100,
    val beatsPerBar: Int = 4,
    val click: Boolean = false,
    val countIn: Boolean = true,
    val clickVolume: Float = 0.7f,
    val loopOn: Boolean = false,
    val loopStart: Long = 0L,
    val loopEnd: Long = 0L,
    val drumsOn: Boolean = false,
    val drumBars: Int = 1,
    /** One string per drum voice, 'x' = hit, one character per 16th step. */
    val drumRows: List<String> = emptyList(),
    val drumVolume: Float = 0.8f,
    val drumSwing: Float = 0f,
    /** Lyrics, chords, tuning, reminders. */
    val notes: String = "",
    /** Marked as a keeper (♥) on the song list. */
    val keeper: Boolean = false,
    /** Section markers, sorted by time. */
    val markers: List<Marker> = emptyList(),
    /** Bars and beats on the timeline, with snapping. Comes on with the click or drums. */
    val grid: Boolean = false,
) {
    /** When the song was made (older songs without that saved: when it last changed). Sets list order. */
    val made: Long get() = if (created > 0) created else modified

    /** Heard in the mix: not muted, and soloed if any track is soloed. */
    fun audible(t: Int): Boolean {
        val ts = tracks[t]
        return !ts.muted && (ts.solo || tracks.none { it.solo })
    }

    /** The beat grid is on when the click or the drums are. */
    val gridOn: Boolean get() = grid

    val hasDrumPattern: Boolean get() = drumRows.any { it.contains('x') }

    /** Nothing recorded and no notes written: not worth keeping. */
    val isBlank: Boolean get() = clips.isEmpty() && notes.isBlank()
    val hasLoop: Boolean get() = loopEnd > loopStart
    val length: Long get() = (clips.filter { !it.hidden }.maxOfOrNull { it.end } ?: 0L).coerceAtLeast(0L)
    val visibleClips: List<Clip> get() = clips.filter { !it.hidden }
    fun passes(group: String): List<Clip> =
        if (group.isEmpty()) emptyList() else clips.filter { it.group == group }.sortedBy { it.pass }
    fun hasAudio(track: Int) = clips.any { it.track == track }
}

private val BACKUP_CLIP = Regex("clips/[A-Za-z0-9]+\\.(pcm|peaks2|mp4)")

class SongRepository(private val root: File) {
    init {
        root.mkdirs()
    }

    private fun dir(songId: String) = File(root, songId)
    fun clipFile(songId: String, clipId: String) = File(dir(songId), "clips/$clipId.pcm")
    fun videoFile(songId: String, fileId: String) = File(dir(songId), "clips/$fileId.mp4")
    private fun peaksFile(songId: String, clipId: String) = File(dir(songId), "clips/$clipId.peaks2")

    fun list(): List<Song> =
        (root.listFiles() ?: emptyArray())
            .filter { it.isDirectory }
            .mapNotNull { load(it.name) }
            .sortedByDescending { it.made }

    fun load(id: String): Song? = try {
        fromJson(JSONObject(File(dir(id), "song.json").readText()))
    } catch (e: Exception) {
        null
    }

    fun save(song: Song) {
        val d = dir(song.id)
        File(d, "clips").mkdirs()
        val tmp = File(d, "song.json.tmp")
        tmp.writeText(toJson(song).toString())
        tmp.renameTo(File(d, "song.json"))
    }

    fun create(name: String): Song {
        val now = System.currentTimeMillis()
        val s = Song(UUID.randomUUID().toString(), name, now, now)
        save(s)
        return s
    }

    fun delete(id: String) {
        dir(id).deleteRecursively()
    }

    fun deleteClip(songId: String, clipId: String) {
        clipFile(songId, clipId).delete()
        peaksFile(songId, clipId).delete()
        File(dir(songId), "clips/$clipId.peaks").delete()
        videoFile(songId, clipId).delete()
    }

    /**
     * Deletes take files the song no longer uses (takes removed or undone in an earlier
     * session). Files stay around while a song is open so undo and redo can bring them back.
     */
    fun cleanup(song: Song) {
        val keep = song.clips.flatMap { listOf(it.fileId, it.audioId) }.toSet()
        File(dir(song.id), "clips").listFiles()?.forEach { f ->
            if (f.isFile && f.name.substringBefore('.') !in keep) f.delete()
        }
    }

    /** Notes that a take is being recorded, so it can be recovered if the app dies mid-take. */
    fun markRecording(songId: String, o: JSONObject) {
        File(dir(songId), "recording.json").writeText(o.toString())
    }

    fun clearRecording(songId: String) {
        File(dir(songId), "recording.json").delete()
    }

    fun readRecording(songId: String): JSONObject? = try {
        File(dir(songId), "recording.json").takeIf { it.exists() }?.let { JSONObject(it.readText()) }
    } catch (e: Exception) {
        null
    }

    fun savePeaks(songId: String, clipId: String, peaks: ByteArray) {
        peaksFile(songId, clipId).writeBytes(peaks)
    }

    /** Copies a song (with its takes, waveforms and video) as a new song named [name]. */
    fun duplicate(s: Song, name: String): Song {
        val id = UUID.randomUUID().toString()
        val dst = File(dir(id), "clips").apply { mkdirs() }
        val keep = s.clips.flatMap { listOf(it.fileId, it.audioId) }.toSet()
        File(dir(s.id), "clips").listFiles()?.forEach { f ->
            if (f.isFile && f.name.substringBefore('.') in keep) f.copyTo(File(dst, f.name), overwrite = true)
        }
        val now = System.currentTimeMillis()
        val n = s.copy(id = id, name = name, created = now, modified = now)
        save(n)
        return n
    }

    /** Writes a whole song (settings, notes, takes, waveforms, video) as one zip. */
    fun exportBackup(songId: String, out: java.io.OutputStream) {
        val d = dir(songId)
        java.util.zip.ZipOutputStream(java.io.BufferedOutputStream(out, 1 shl 16)).use { z ->
            fun put(name: String, f: File) {
                z.putNextEntry(java.util.zip.ZipEntry(name))
                f.inputStream().use { it.copyTo(z) }
                z.closeEntry()
            }
            put("song.json", File(d, "song.json"))
            File(d, "clips").listFiles()
                ?.filter { it.isFile && BACKUP_CLIP.matches("clips/${it.name}") }
                ?.sortedBy { it.name }
                ?.forEach { put("clips/${it.name}", it) }
        }
    }

    /** Reads a song backup into a new song. Returns null if it isn't a Demo-tape backup. */
    fun importBackup(input: java.io.InputStream): Song? {
        val id = UUID.randomUUID().toString()
        val d = dir(id)
        File(d, "clips").mkdirs()
        var json: String? = null
        try {
            java.util.zip.ZipInputStream(java.io.BufferedInputStream(input, 1 shl 16)).use { z ->
                while (true) {
                    val e = z.nextEntry ?: break
                    val n = e.name
                    when {
                        e.isDirectory -> {}
                        n == "song.json" -> json = z.readBytes().toString(Charsets.UTF_8)
                        BACKUP_CLIP.matches(n) -> File(d, n).outputStream().use { z.copyTo(it) }
                    }
                }
            }
            val o = JSONObject(json ?: error("not a backup"))
            o.put("id", id)
            o.put("modified", System.currentTimeMillis())
            val s = fromJson(o)
            save(s)
            return s
        } catch (e: Exception) {
            d.deleteRecursively()
            return null
        }
    }

    fun loadPeaks(songId: String, clipId: String): ByteArray? =
        peaksFile(songId, clipId).takeIf { it.exists() }?.readBytes()

    private fun toJson(s: Song): JSONObject = JSONObject().apply {
        put("id", s.id)
        put("name", s.name)
        put("created", s.created)
        put("modified", s.modified)
        put("tracks", JSONArray().apply {
            s.tracks.forEach { t ->
                put(
                    JSONObject().put("volume", t.volume.toDouble()).put("muted", t.muted)
                        .put("eq", JSONArray().apply { t.eq.forEach { g -> put(g.toDouble()) } })
                        .put("pan", t.pan.toDouble())
                        .put("tape", t.tape.toDouble())
                        .put("trim", t.trim.toDouble())
                        .put("name", t.name)
                        .put("solo", t.solo)
                )
            }
        })
        put("bpm", s.bpm)
        put("beatsPerBar", s.beatsPerBar)
        put("click", s.click)
        put("countIn", s.countIn)
        put("clickVolume", s.clickVolume.toDouble())
        put("loopOn", s.loopOn)
        put("loopStart", s.loopStart)
        put("loopEnd", s.loopEnd)
        put("drumsOn", s.drumsOn)
        put("drumBars", s.drumBars)
        put("drumRows", JSONArray(s.drumRows))
        put("drumVolume", s.drumVolume.toDouble())
        put("drumSwing", s.drumSwing.toDouble())
        put("notes", s.notes)
        put("keeper", s.keeper)
        put("grid", s.grid)
        put("markers", JSONArray().apply {
            s.markers.forEach { m -> put(JSONObject().put("id", m.id).put("frame", m.frame).put("name", m.name)) }
        })
        put("clips", JSONArray().apply {
            s.clips.forEach { c ->
                put(
                    JSONObject()
                        .put("id", c.id)
                        .put("track", c.track)
                        .put("start", c.start)
                        .put("nudge", c.nudge)
                        .put("length", c.length)
                        .put("created", c.created)
                        .put("device", c.device)
                        .put("skip", c.skip)
                        .put("file", c.file)
                        .put("group", c.group)
                        .put("pass", c.pass)
                        .put("hidden", c.hidden)
                        .put("video", c.video)
                        .put("videoOffset", c.videoOffset)
                        .put("videoHidden", c.videoHidden)
                        .put("videoRotation", c.videoRotation)
                        .put("gainDb", c.gainDb.toDouble())
                        .put("denoise", c.denoise)
                        .put("declick", c.declick)
                        .put("note", c.note)
                )
            }
        })
    }

    private fun fromJson(o: JSONObject): Song {
        val tj = o.optJSONArray("tracks") ?: JSONArray()
        val tracks = List(TRACKS) { i ->
            val t = tj.optJSONObject(i)
            if (t == null) TrackState()
            else TrackState(
                volume = t.optDouble("volume", 0.8).toFloat(),
                muted = t.optBoolean("muted", false),
                eq = t.optJSONArray("eq")?.let { a ->
                    val g = List(a.length()) { b -> a.optDouble(b, 0.0).toFloat().coerceIn(-12f, 12f) }
                    if (g.size == 8) app.demotape.audio.GraphicEq.fromEight(g)
                    else List(app.demotape.audio.GraphicEq.BANDS) { b -> g.getOrElse(b) { 0f } }
                } ?: app.demotape.audio.GraphicEq.fromTone(
                    // Songs from before the 8-band EQ: carry the old tone knobs over.
                    t.optDouble("low", 0.0).toFloat(), t.optDouble("mid", 0.0).toFloat(),
                    t.optDouble("high", 0.0).toFloat(), t.optDouble("midFreq", 1000.0).toFloat(),
                ),
                pan = t.optDouble("pan", 0.0).toFloat(),
                tape = t.optDouble("tape", 0.0).toFloat().coerceIn(0f, 1f),
                trim = t.optDouble("trim", 0.0).toFloat(),
                name = t.optString("name", ""),
                solo = t.optBoolean("solo", false),
            )
        }
        val cj = o.optJSONArray("clips") ?: JSONArray()
        val clips = (0 until cj.length()).map { i ->
            val c = cj.getJSONObject(i)
            Clip(
                id = c.getString("id"),
                track = c.getInt("track"),
                start = c.getLong("start"),
                nudge = c.optLong("nudge", 0L),
                length = c.getLong("length"),
                created = c.optLong("created", 0L),
                device = c.optString("device", ""),
                skip = c.optLong("skip", 0L),
                file = c.optString("file", ""),
                group = c.optString("group", ""),
                pass = c.optInt("pass", 0),
                hidden = c.optBoolean("hidden", false),
                video = c.optBoolean("video", false),
                videoOffset = c.optLong("videoOffset", 0L),
                videoHidden = c.optBoolean("videoHidden", false),
                videoRotation = Math.floorMod(c.optInt("videoRotation", 0), 360) / 90 * 90,
                gainDb = c.optDouble("gainDb", 0.0).toFloat(),
                denoise = c.optInt("denoise", 0).coerceIn(0, 3),
                declick = c.optBoolean("declick", false),
                note = c.optString("note", ""),
            )
        }
        return Song(
            id = o.getString("id"),
            name = o.optString("name", "Untitled"),
            created = o.optLong("created", 0L),
            modified = o.optLong("modified", 0L),
            tracks = tracks,
            clips = clips,
            bpm = o.optInt("bpm", 100).coerceIn(30, 300),
            beatsPerBar = o.optInt("beatsPerBar", 4).coerceIn(1, 12),
            click = o.optBoolean("click", false),
            countIn = o.optBoolean("countIn", true),
            clickVolume = o.optDouble("clickVolume", 0.7).toFloat(),
            loopOn = o.optBoolean("loopOn", false),
            loopStart = o.optLong("loopStart", 0L),
            loopEnd = o.optLong("loopEnd", 0L),
            drumsOn = o.optBoolean("drumsOn", false),
            // Songs saved while drums briefly had four patterns keep pattern A.
            drumBars = (o.optJSONArray("drumPats")?.optJSONObject(0)?.optInt("bars", 1) ?: o.optInt("drumBars", 1)).coerceIn(1, 4),
            drumRows = (o.optJSONArray("drumRows") ?: o.optJSONArray("drumPats")?.optJSONObject(0)?.optJSONArray("rows"))
                ?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList(),
            drumVolume = o.optDouble("drumVolume", 0.8).toFloat(),
            drumSwing = o.optDouble("drumSwing", 0.0).toFloat(),
            notes = o.optString("notes", ""),
            keeper = o.optBoolean("keeper", false),
            // Songs from before the grid button: the grid was on whenever the click or drums were.
            grid = if (o.has("grid")) o.optBoolean("grid") else (o.optBoolean("click", false) || o.optBoolean("drumsOn", false)),
            markers = o.optJSONArray("markers")?.let { a ->
                (0 until a.length()).mapNotNull { i ->
                    val m = a.optJSONObject(i) ?: return@mapNotNull null
                    Marker(m.optString("id", "m$i"), m.optLong("frame", 0L).coerceAtLeast(0L), m.optString("name", ""))
                }.sortedBy { it.frame }
            } ?: emptyList(),
        )
    }
}
