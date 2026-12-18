package com.anavmarinova.kasetka

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.net.Uri
import android.os.PowerManager
import android.os.SystemClock
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/** A song file from the phone (e.g. an AI-generated track), copied into Kasetka so it always stays playable. */
data class LocalSong(val file: String, val title: String, val artist: String)

object LocalSongs {
    fun dir(ctx: Context) = File(ctx.filesDir, "songs").apply { mkdirs() }
    fun file(ctx: Context, s: LocalSong) = File(dir(ctx), s.file)

    /** Copies the picked/shared audio files in and reads their titles, artists and cover art. */
    suspend fun import(ctx: Context, uris: List<Uri>): Pair<List<LocalSong>, String?> = withContext(Dispatchers.IO) {
        val songs = ArrayList<LocalSong>()
        var cover: String? = null
        for (uri in uris) {
            try {
                var display = "Song"
                ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0)?.let { display = it }
                }
                val ext = display.substringAfterLast('.', "mp3").take(5).lowercase()
                val name = UUID.randomUUID().toString() + "." + ext
                val dest = File(dir(ctx), name)
                ctx.contentResolver.openInputStream(uri)?.use { input -> dest.outputStream().use { input.copyTo(it) } } ?: continue
                var title = display.substringBeforeLast('.')
                var artist = ""
                val r = MediaMetadataRetriever()
                try {
                    r.setDataSource(dest.path)
                    r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)?.takeIf { it.isNotBlank() }?.let { title = it }
                    r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)?.takeIf { it.isNotBlank() }?.let { artist = it }
                    if (cover == null) r.embeddedPicture?.let { bytes ->
                        val c = File(File(ctx.filesDir, "covers").apply { mkdirs() }, "$name.jpg")
                        c.writeBytes(bytes); cover = "file://" + c.path
                    }
                } catch (e: Exception) { } finally { try { r.release() } catch (e: Exception) { } }
                songs.add(LocalSong(name, title.take(80), artist.take(60)))
            } catch (e: Exception) { MediaHub.log("couldn't add a song: ${e.message}") }
        }
        songs to cover
    }

    fun delete(ctx: Context, t: Tape) {
        t.songs?.forEach { file(ctx, it).delete() }
        t.cover?.takeIf { it.startsWith("file://") }?.let { File(it.removePrefix("file://")).delete() }
    }
}

/** Plays song files from the phone, one after another, reporting into the same deck as YouTube tapes. */
object LocalPlayer {
    private var mp: MediaPlayer? = null
    private var ctx: Context? = null
    private var songs: List<LocalSong> = emptyList()
    private var index = 0
    private var tapeId: String? = null
    private var art: Bitmap? = null
    /** Android must finish opening a file before it can be asked anything about it. */
    private var prepared = false
    private var playWhenReady = false
    private var pendingStart = 0
    var repeatOne = false
        set(v) { field = v; try { mp?.isLooping = v } catch (e: Exception) { } }

    /** True while a phone-songs tape is in the deck. */
    val active: Boolean get() = tapeId != null

    fun load(c: Context, t: Tape, play: Boolean) {
        ctx = c.applicationContext
        stop()
        tapeId = t.id
        songs = t.songs ?: emptyList()
        art = t.cover?.takeIf { it.startsWith("file://") }?.let { BitmapFactory.decodeFile(it.removePrefix("file://")) }
        val start = if (t.resumeIndex in songs.indices) t.resumeIndex else 0
        prepare(start, if (start == t.resumeIndex) (t.resumeTime * 1000).toInt() else 0, play)
    }

    private fun prepare(i: Int, startMs: Int, play: Boolean) {
        val c = ctx ?: return
        if (i !in songs.indices) return
        index = i
        release()
        prepared = false; playWhenReady = play; pendingStart = startMs
        val f = LocalSongs.file(c, songs[i])
        if (!f.exists()) { MediaHub.log("song file missing: ${songs[i].title}"); if (i + 1 < songs.size) prepare(i + 1, 0, play); return }
        mp = MediaPlayer().apply {
            setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            setWakeMode(c, PowerManager.PARTIAL_WAKE_LOCK)
            setDataSource(f.path)
            isLooping = repeatOne
            setOnPreparedListener { p ->
                prepared = true
                if (pendingStart > 0) p.seekTo(pendingStart)
                if (playWhenReady) p.start()
                report()
            }
            setOnCompletionListener { onSongDone() }
            setOnErrorListener { _, what, extra ->
                MediaHub.log("couldn't play ${songs.getOrNull(index)?.title} (error $what/$extra)")
                prepared = false
                // Skip a broken song, but never treat the tape as finished because of an error
                if (index + 1 < songs.size) prepare(index + 1, 0, true)
                else { MediaHub.showError("This song file couldn't be played."); report() }
                true
            }
            prepareAsync()
        }
        report()
    }

    private fun onSongDone() {
        if (repeatOne) { mp?.seekTo(0); mp?.start(); report(); return }
        if (index + 1 < songs.size) prepare(index + 1, 0, true)
        else { report(); MediaHub.tapeEnded() }
    }

    private fun release() { try { mp?.release() } catch (e: Exception) { }; mp = null }

    fun stop() { release(); tapeId = null }

    fun play() {
        if (!prepared) { playWhenReady = true; if (mp == null) prepare(index, 0, true); return }
        try { mp?.start() } catch (e: Exception) { }; report()
    }
    fun pause() { playWhenReady = false; if (prepared) try { mp?.pause() } catch (e: Exception) { }; report() }
    fun next() { if (index + 1 < songs.size) prepare(index + 1, 0, true) }
    fun prev() {
        val pos = if (prepared) try { mp?.currentPosition ?: 0 } catch (e: Exception) { 0 } else 0
        if ((pos > 3000 || index == 0) && prepared) { mp?.seekTo(0); report() } else if (index > 0) prepare(index - 1, 0, true)
    }
    fun seekTo(ms: Long) {
        if (!prepared) { pendingStart = ms.coerceAtLeast(0).toInt(); return }
        try { mp?.seekTo(ms.coerceAtLeast(0).toInt()) } catch (e: Exception) { }; report()
    }
    fun skipTo(i: Long) = prepare(i.toInt(), 0, true)

    /** Push the current song, position and play state into the deck. */
    fun report() {
        val id = tapeId ?: return
        val p = mp
        val s = songs.getOrNull(index)
        val playing = try { p?.isPlaying == true } catch (e: Exception) { false }
        if (!prepared) {
            MediaHub.setLocalState(Deck(connected = true, tapeId = id, title = s?.title ?: "", artist = s?.artist ?: "",
                art = art, mediaId = s?.file, playing = false, position = pendingStart.toLong(),
                positionAt = SystemClock.elapsedRealtime(),
                queue = songs.mapIndexed { i, x -> QItem(i.toLong(), x.title, x.artist, null, null) }, activeQueueId = index.toLong()))
            return
        }
        val pos = try { p?.currentPosition?.toLong() ?: 0L } catch (e: Exception) { 0L }
        val dur = try { p?.duration?.toLong()?.takeIf { it > 0 } ?: 0L } catch (e: Exception) { 0L }
        MediaHub.setLocalState(Deck(
            connected = true, tapeId = id,
            title = s?.title ?: "", artist = s?.artist ?: "", art = art,
            mediaId = s?.file, playing = playing,
            position = pos, positionAt = SystemClock.elapsedRealtime(), duration = dur,
            queue = songs.mapIndexed { i, x -> QItem(i.toLong(), x.title, x.artist, null, null) },
            activeQueueId = index.toLong(),
        ))
    }
}
