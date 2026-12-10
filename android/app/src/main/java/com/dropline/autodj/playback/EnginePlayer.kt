package com.dropline.autodj.playback

import android.net.Uri
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import com.dropline.autodj.data.DropLineControllerImpl
import com.dropline.autodj.state.AppState
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Media3 [Player] facade over the mix engine, for the media notification, lock screen, Bluetooth /
 * headset buttons and Android Auto-style controllers: play/pause, "next" = skip(), current track
 * metadata (title, channel, YouTube thumbnail as artwork). Lives on the main looper; it re-reads
 * the controller state whenever it changes (main thread only, as SimpleBasePlayer requires).
 */
@OptIn(UnstableApi::class)
class EnginePlayer(private val controller: DropLineControllerImpl, looper: Looper = Looper.getMainLooper()) : SimpleBasePlayer(looper) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private data class Key(val uid: Long?, val title: String?, val running: Boolean?, val hasEngine: Boolean, val next: String?, val listening: Boolean, val partyTitle: String?, val partyStatus: String?)

    init {
        scope.launch {
            controller.state
                .map { s -> Key(s.nowPlaying?.uid, s.nowPlaying?.title, s.engine?.running, s.engine != null, s.upNext?.title, s.party.joining, s.party.meta?.title, s.party.status) }
                .distinctUntilChanged()
                .collect { invalidateState() }
        }
    }

    override fun getState(): State {
        val st: AppState = controller.state.value
        if (st.party.joining) return listeningState(st)
        val e = controller.engine
        val running = e?.isRunning == true
        val np = st.nowPlaying
        val commands = Player.Commands.Builder()
            .addAll(
                Player.COMMAND_PLAY_PAUSE, Player.COMMAND_STOP, Player.COMMAND_RELEASE,
                Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                Player.COMMAND_GET_CURRENT_MEDIA_ITEM, Player.COMMAND_GET_METADATA, Player.COMMAND_GET_TIMELINE,
            ).build()
        val meta = MediaMetadata.Builder()
            .setTitle(np?.title ?: "DropLine")
            .setDisplayTitle(np?.title ?: "DropLine")
            .setArtist(np?.artist ?: if (e == null) "Auto-DJ" else st.statusText)
            .setSubtitle(st.upNext?.let { "Next: ${it.title}" } ?: np?.artist)
            .setArtworkUri(np?.thumbnailUrl?.let(Uri::parse))
            .setIsPlayable(true)
            .setIsBrowsable(false)
            .build()
        val uid = np?.uid ?: 0L
        val item = MediaItemData.Builder(uid)
            .setMediaItem(MediaItem.Builder().setMediaId(uid.toString()).setMediaMetadata(meta).build())
            .setMediaMetadata(meta)
            .setDurationUs(np?.durationSec?.let { (it * 1_000_000).toLong() } ?: androidx.media3.common.C.TIME_UNSET)
            .setIsSeekable(false)
            .setIsDynamic(true)
            .build()
        val state = when {
            e == null -> Player.STATE_IDLE
            np == null && running -> Player.STATE_BUFFERING
            else -> Player.STATE_READY
        }
        return State.Builder()
            .setAvailableCommands(commands)
            .setPlayWhenReady(running, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackState(state)
            .setPlaylist(listOf(item))
            .setCurrentMediaItemIndex(0)
            .setContentPositionMs { currentPositionMs() }
            .build()
    }

    /** Joined a Listen Together session: show the host's track, "pause" leaves the session. */
    private fun listeningState(st: AppState): State {
        val m = st.party.meta
        val meta = MediaMetadata.Builder()
            .setTitle(m?.title ?: "Listen Together")
            .setDisplayTitle(m?.title ?: "Listen Together")
            .setArtist(m?.channel?.takeIf { it.isNotBlank() } ?: (st.party.status ?: "Connecting…"))
            .setSubtitle(m?.next?.let { "Next: $it" } ?: "Listening live · code ${st.party.code ?: ""}")
            .setArtworkUri(m?.ytId?.let { Uri.parse("https://i.ytimg.com/vi/$it/hqdefault.jpg") })
            .setIsPlayable(true)
            .setIsBrowsable(false)
            .build()
        val item = MediaItemData.Builder("party")
            .setMediaItem(MediaItem.Builder().setMediaId("party").setMediaMetadata(meta).build())
            .setMediaMetadata(meta)
            .setIsSeekable(false)
            .setIsDynamic(true)
            .build()
        val commands = Player.Commands.Builder()
            .addAll(Player.COMMAND_PLAY_PAUSE, Player.COMMAND_STOP, Player.COMMAND_RELEASE,
                Player.COMMAND_GET_CURRENT_MEDIA_ITEM, Player.COMMAND_GET_METADATA, Player.COMMAND_GET_TIMELINE)
            .build()
        return State.Builder()
            .setAvailableCommands(commands)
            .setPlayWhenReady(true, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackState(Player.STATE_READY)
            .setPlaylist(listOf(item))
            .setCurrentMediaItemIndex(0)
            .setContentPositionMs(0)
            .build()
    }

    private fun currentPositionMs(): Long {
        val snap = controller.engineSnapshot() ?: return 0
        val cur = snap.current ?: return 0
        val deck = snap.decks.firstOrNull { it.track?.track?.uid == cur.track.uid } ?: return 0
        return (deck.position * 1000).toLong().coerceAtLeast(0)
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        controller.setPlaying(playWhenReady)
        return Futures.immediateVoidFuture()
    }

    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        if (controller.isListening()) return Futures.immediateVoidFuture()
        if (seekCommand == Player.COMMAND_SEEK_TO_NEXT || seekCommand == Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM) controller.skip()
        return Futures.immediateVoidFuture()
    }

    override fun handleStop(): ListenableFuture<*> {
        controller.setPlaying(false)
        return Futures.immediateVoidFuture()
    }

    override fun handleRelease(): ListenableFuture<*> {
        scope.cancel()
        return Futures.immediateVoidFuture()
    }
}
