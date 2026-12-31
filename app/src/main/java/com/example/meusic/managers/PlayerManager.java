package com.example.meusic.managers;

import android.content.ContentUris;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.MediaStore;
import android.widget.Toast;

import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.Player;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.session.MediaSession;

import com.example.meusic.models.Song;
import com.example.meusic.services.PlaybackService;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class PlayerManager {
    private static PlayerManager instance;
    private Context appContext;
    private ExoPlayer player;
    private List<Song> queue;
    private int currentIndex = -1;
    private boolean isPlaying = false;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private Runnable updateProgressRunnable;

    private AudioManager audioManager;
    private AudioFocusRequest audioFocusRequest;
    private MediaSession mediaSession;
    private PowerManager.WakeLock wakeLock;

    private Bitmap currentAlbumArt;
    private final ExecutorService artExecutor = Executors.newSingleThreadExecutor();

    public enum PlaybackMode {
        SHUFFLE, REPEAT_NONE, REPEAT_ALL, REPEAT_ONE
    }

    private PlaybackMode playbackMode = PlaybackMode.REPEAT_ALL;

    public interface OnPlaybackModeChangedListener {
        void onPlaybackModeChanged(PlaybackMode mode);
    }

    public interface PlayerStateListener {
        void onSongChanged(Song song);

        void onPlaybackStateChanged(boolean isPlaying);

        void onProgressChanged(int currentMs, int totalMs);
    }

    private final CopyOnWriteArrayList<OnPlaybackModeChangedListener> modeListeners = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<PlayerStateListener> listeners = new CopyOnWriteArrayList<>();

    private PlayerManager() {
    }

    public static synchronized PlayerManager getInstance() {
        if (instance == null)
            instance = new PlayerManager();
        return instance;
    }

    public void init(Context context) {
        if (appContext == null) {
            appContext = context.getApplicationContext();
            audioManager = (AudioManager) appContext.getSystemService(Context.AUDIO_SERVICE);
            setupWakeLock();
            buildPlayer();
        }
    }

    private void buildPlayer() {
        if (player != null)
            return;

        androidx.media3.common.AudioAttributes attributes = new androidx.media3.common.AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                .build();

        player = new ExoPlayer.Builder(appContext)
                .setAudioAttributes(attributes, true)
                .build();

        player.addListener(new Player.Listener() {
            @Override
            public void onIsPlayingChanged(boolean playing) {
                isPlaying = playing;
                if (playing) {
                    acquireWakeLock();
                    startProgressUpdate();
                } else {
                    releaseWakeLock();
                    stopProgressUpdate();
                }
                notifyPlaybackState();
                updateServiceNotification();
            }

            @Override
            public void onMediaItemTransition(MediaItem mediaItem, int reason) {
                int index = player.getCurrentMediaItemIndex();
                if (index >= 0 && queue != null && index < queue.size()) {
                    currentIndex = index;
                    updateCurrentSongMetadata();
                    notifySongChanged();
                }
            }

            @Override
            public void onPlaybackStateChanged(int state) {
                if (state == Player.STATE_ENDED && playbackMode == PlaybackMode.REPEAT_NONE) {
                    isPlaying = false;
                    notifyPlaybackState();
                }
            }
        });

        applyPlaybackMode();
    }

    public ExoPlayer getPlayer() {
        if (player == null && appContext != null)
            buildPlayer();
        return player;
    }

    public MediaSession getMediaSession() {
        return mediaSession;
    }

    public void setMediaSession(MediaSession session) {
        if (mediaSession != null && mediaSession != session)
            mediaSession.release();
        mediaSession = session;
    }

    public void setQueue(List<Song> currentQueue) {
        queue = currentQueue;
    }

    /**
     * Replaces the queue contents IN PLACE (the List instance itself is kept),
     * then re-syncs currentIndex and the ExoPlayer media items to match the new
     * order while keeping the same song playing at the same playback position.
     *
     * This is the single source-of-truth update path used when the global song
     * list is re-sorted: every component that holds a reference to this queue
     * (MainActivity, adapters bound to MusicLibrary.getSongs(), ...) sees the
     * new order immediately, and no stale index can survive the reorder.
     */
    public void replaceQueueInPlace(List<Song> newOrder) {
        if (newOrder == null || newOrder.isEmpty())
            return;

        // Remember what is actually playing right now (prefer ExoPlayer's truth).
        long playingId = -1;
        if (player != null) {
            MediaItem current = player.getCurrentMediaItem();
            if (current != null && current.mediaId != null) {
                try {
                    playingId = Long.parseLong(current.mediaId);
                } catch (NumberFormatException ignored) {
                }
            }
        }
        if (playingId < 0)
            playingId = getCurrentSongId();

        final long songId = playingId;

        // Swap contents without swapping the List reference. If the caller passed
        // a copy, assign it first so queue and the caller's list stay in sync.
        if (queue == null) {
            queue = newOrder;
        } else if (queue != newOrder) {
            queue.clear();
            queue.addAll(newOrder);
        }

        int newIndex = indexOfSong(songId);
        if (newIndex < 0) {
            // The previously playing song is gone from the new list; keep index sane.
            if (currentIndex >= queue.size())
                currentIndex = queue.size() - 1;
            return;
        }
        currentIndex = newIndex;

        if (player == null)
            return;

        if (player.getPlaybackState() == Player.STATE_IDLE) {
            // Not prepared; just remember the index, nothing to re-sync.
            return;
        }

        // Rebuild ExoPlayer's playlist in the new order and seek to the same
        // song/position so playback never skips or restarts.
        List<MediaItem> items = new ArrayList<>();
        for (Song s : queue)
            items.add(createMediaItem(s));

        long position = player.getCurrentPosition();
        boolean wasPlaying = player.isPlaying();
        player.setMediaItems(items, newIndex, position);
        applyPlaybackMode();
        player.prepare();
        if (wasPlaying)
            player.play();
    }

    /**
     * Position of the song with the given id inside the current queue,
     * or -1 when not found / no queue.
     */
    public int indexOfSong(long songId) {
        if (queue == null || songId < 0)
            return -1;
        for (int i = 0; i < queue.size(); i++) {
            if (queue.get(i).getId() == songId)
                return i;
        }
        return -1;
    }

    /**
     * Moves currentIndex to the position of the song with the given id in the
     * current queue. Used when the queue's order changes (e.g. after sorting) so
     * that "next/previous" and getCurrentSong() keep referring to the right songs.
     */
    public void setCurrentIndexById(long songId) {
        int index = indexOfSong(songId);
        if (index < 0)
            return;
        currentIndex = index;
        if (player != null && player.getCurrentMediaItemIndex() != index)
            player.seekTo(index, player.getCurrentPosition());
    }

    public void addListener(PlayerStateListener listener) {
        if (!listeners.contains(listener))
            listeners.add(listener);
    }

    public void removeListener(PlayerStateListener listener) {
        listeners.remove(listener);
    }

    public Bitmap getCurrentAlbumArt() {
        return currentAlbumArt;
    }

    public void playSong(Song song, List<Song> newQueue) {
        if (appContext == null)
            return;
        queue = newQueue;
        currentIndex = newQueue.indexOf(song);
        if (currentIndex < 0)
            return;

        buildPlayer();
        List<MediaItem> items = new ArrayList<>();
        for (Song s : newQueue)
            items.add(createMediaItem(s));

        player.setMediaItems(items, currentIndex, 0);
        applyPlaybackMode();
        player.prepare();
        player.play();

        updateCurrentSongMetadata();
        notifySongChanged();
        updateServiceNotification();
    }

    public void playPause() {
        buildPlayer();
        if (player == null)
            return;

        if (queue == null || queue.isEmpty()) {
            Toast.makeText(appContext, "There are no songs", Toast.LENGTH_LONG).show();
            return;
        }

        if (player.getPlaybackState() == Player.STATE_IDLE) {
            playSong(queue.get(Math.max(0, currentIndex)), queue);
            return;
        }

        if (player.isPlaying()) {
            player.pause();
        } else {
            player.play();
        }

        updateServiceNotification();
    }

    public void stopPlayback() {
        releasePlayer();
        stopService();
    }

    public void next() {
        if (queue == null || queue.isEmpty())
            return;
        buildPlayer();
        if (player == null)
            return;

        if (playbackMode == PlaybackMode.REPEAT_ONE) {
            player.seekTo(0);
            player.play();
            return;
        }

        if (player.hasNextMediaItem()) {
            player.seekToNextMediaItem();
            player.play();
        } else if (playbackMode == PlaybackMode.REPEAT_ALL) {
            player.seekToDefaultPosition(0);
            player.play();
        } else {
            stopPlayback();
        }
    }

    public void prev() {
        if (queue == null || queue.isEmpty())
            return;
        buildPlayer();
        if (player == null)
            return;

        if (playbackMode == PlaybackMode.REPEAT_ONE) {
            player.seekTo(0);
            player.play();
            return;
        }

        if (player.hasPreviousMediaItem()) {
            player.seekToPreviousMediaItem();
            player.play();
        } else if (playbackMode == PlaybackMode.REPEAT_ALL) {
            player.seekToDefaultPosition(queue.size() - 1);
            player.play();
        } else {
            player.seekTo(0);
        }
    }

    public void seekTo(int positionMs) {
        if (player != null)
            player.seekTo(positionMs);
    }

    public boolean isPlaying() {
        return player != null && player.isPlaying();
    }

    public long getCurrentSongId() {
        Song song = getCurrentSong();
        return song != null ? song.getId() : -1;
    }

    public boolean isSongPlaying(long songId) {
        return isPlaying() && getCurrentSongId() == songId;
    }

    public Song getCurrentSong() {
        return queue != null && currentIndex >= 0 && currentIndex < queue.size()
                ? queue.get(currentIndex)
                : null;
    }

    private MediaItem createMediaItem(Song song) {
        Uri trackUri = ContentUris.withAppendedId(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, song.getId());

        return new MediaItem.Builder()
                .setMediaId(String.valueOf(song.getId()))
                .setUri(trackUri)
                .setMediaMetadata(new MediaMetadata.Builder()
                        .setTitle(song.getTitle())
                        .setArtist(song.getArtist())
                        .setAlbumTitle(song.getAlbum())
                        .build())
                .build();
    }

    private void updateCurrentSongMetadata() {

        final Song song = getCurrentSong();
        if (song == null)
            return;

        artExecutor.execute(() -> {
            Bitmap art = getAlbumArtBitmap(song); // off the main thread now
            handler.post(() -> {
                currentAlbumArt = art;
                updateServiceNotification(); // notification can use it now
            });
        });
    }

    public void releasePlayer() {
        stopProgressUpdate();
        if (player != null) {
            player.stop();
            player.clearMediaItems();
            player.release();
            player = null;
        }
        isPlaying = false;
        // abandonAudioFocus();
        releaseWakeLock();
        notifyPlaybackState();
    }

    /*
     * commented for now because ExoPlayer handles focus.
     * The one case where we'd use it:
     * ExoPlayer pauses on CAN_DUCK instead of lowering the volume,
     * so a notification or a Maps prompt stops your track instead of
     * ducking under it. that's the only real reason
     * to go custom.
     */
    // private boolean requestAudioFocus() {
    // if (audioManager == null)
    // return true;

    // android.media.AudioAttributes attributes = new
    // android.media.AudioAttributes.Builder()
    // .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
    // .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
    // .build();

    // if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
    // audioFocusRequest = new
    // AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
    // .setAudioAttributes(attributes)
    // .setOnAudioFocusChangeListener(audioFocusChangeListener)
    // .build();
    // return audioManager.requestAudioFocus(audioFocusRequest) ==
    // AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
    // }

    // return audioManager.requestAudioFocus(
    // audioFocusChangeListener, AudioManager.STREAM_MUSIC,
    // AudioManager.AUDIOFOCUS_GAIN) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
    // }

    // private void abandonAudioFocus() {
    // if (audioManager == null)
    // return;
    // if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && audioFocusRequest !=
    // null) {
    // audioManager.abandonAudioFocusRequest(audioFocusRequest);
    // } else {
    // audioManager.abandonAudioFocus(audioFocusChangeListener);
    // }
    // }

    // private final AudioManager.OnAudioFocusChangeListener
    // audioFocusChangeListener = focus -> {
    // if (player == null)
    // return;
    // if (focus == AudioManager.AUDIOFOCUS_LOSS ||
    // focus == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
    // player.pause();
    // } else if (focus == AudioManager.AUDIOFOCUS_GAIN) {
    // player.setVolume(1f);
    // } else if (focus == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
    // player.setVolume(0.2f);
    // }
    // };

    private Bitmap getAlbumArtBitmap(Song song) {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            Uri uri = ContentUris.withAppendedId(
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, song.getId());
            retriever.setDataSource(appContext, uri);
            byte[] art = retriever.getEmbeddedPicture();
            if (art != null) {
                Bitmap bitmap = BitmapFactory.decodeByteArray(art, 0, art.length);
                return Bitmap.createScaledBitmap(bitmap, 256, 256, true);
            }
        } catch (Exception ignored) {
        } finally {
            try {
                retriever.release();
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    private void applyPlaybackMode() {
        if (player == null)
            return;

        switch (playbackMode) {
            case REPEAT_ONE:
                player.setRepeatMode(Player.REPEAT_MODE_ONE);
                player.setShuffleModeEnabled(false);
                break;
            // But REPEAT_NONE here until i Fix it
            case REPEAT_NONE:
            case REPEAT_ALL:
                player.setRepeatMode(Player.REPEAT_MODE_ALL);
                player.setShuffleModeEnabled(false);
                break;
            case SHUFFLE:
                player.setRepeatMode(Player.REPEAT_MODE_ALL);
                player.setShuffleModeEnabled(true);
                break;
            // case REPEAT_NONE:
            // player.setRepeatMode(Player.REPEAT_MODE_OFF);
            // player.setShuffleModeEnabled(false);
            // break;
        }
    }

    private void setupWakeLock() {
        PowerManager pm = (PowerManager) appContext.getSystemService(Context.POWER_SERVICE);
        if (pm != null) {
            wakeLock = pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK, "MyApp::MusicWakeLock");
        }
    }

    private void acquireWakeLock() {
        if (wakeLock != null && !wakeLock.isHeld()) {
            wakeLock.acquire(10 * 60 * 1000L);
        }
    }

    private void releaseWakeLock() {
        if (wakeLock != null && wakeLock.isHeld())
            wakeLock.release();
    }

    private void updateServiceNotification() {
        if (appContext == null)
            return;
        android.content.Intent intent = new android.content.Intent(
                appContext, PlaybackService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            appContext.startForegroundService(intent);
        } else {
            appContext.startService(intent);
        }
    }

    private void stopService() {
        if (appContext != null) {
            appContext.stopService(new android.content.Intent(
                    appContext, PlaybackService.class));
        }
    }

    private void startProgressUpdate() {
        if (updateProgressRunnable != null)
            return;
        updateProgressRunnable = new Runnable() {
            @Override
            public void run() {
                if (player != null && player.isPlaying())
                    notifyProgress();
                handler.postDelayed(this, 1000);
            }
        };
        handler.post(updateProgressRunnable);
    }

    private void stopProgressUpdate() {
        if (updateProgressRunnable != null) {
            handler.removeCallbacks(updateProgressRunnable);
            updateProgressRunnable = null;
        }
    }

    private void notifySongChanged() {
        Song song = getCurrentSong();
        if (song != null) {
            for (PlayerStateListener l : listeners)
                l.onSongChanged(song);
        }
    }

    private void notifyPlaybackState() {
        for (PlayerStateListener l : listeners)
            l.onPlaybackStateChanged(isPlaying());
    }

    private void notifyProgress() {
        if (player != null && player.getDuration() != C.TIME_UNSET) {
            int current = (int) player.getCurrentPosition();
            int total = (int) player.getDuration();
            for (PlayerStateListener l : listeners)
                l.onProgressChanged(current, total);
        }
    }

    public void addModeListener(OnPlaybackModeChangedListener listener) {
        if (!modeListeners.contains(listener))
            modeListeners.add(listener);
    }

    public void removeModeListener(OnPlaybackModeChangedListener listener) {
        modeListeners.remove(listener);
    }

    private void notifyPlaybackModeChanged() {
        for (OnPlaybackModeChangedListener l : modeListeners) {
            l.onPlaybackModeChanged(playbackMode);
        }
    }

    public void cyclePlaybackMode() {
        switch (playbackMode) {
            case REPEAT_ALL:
                playbackMode = PlaybackMode.REPEAT_ONE;
                break;
            case REPEAT_ONE:
                playbackMode = PlaybackMode.SHUFFLE;
                break;
            case SHUFFLE:
                playbackMode = PlaybackMode.REPEAT_NONE;
                break;
            case REPEAT_NONE:
                playbackMode = PlaybackMode.REPEAT_ALL;
                break;
        }
        applyPlaybackMode();
        notifyPlaybackModeChanged();
    }

    public void setPlaybackMode(PlaybackMode mode) {
        playbackMode = mode;
        applyPlaybackMode();
        notifyPlaybackModeChanged();
    }

    public PlaybackMode getPlaybackMode() {
        return playbackMode;
    }

    public void destroyEverything() {
        releasePlayer();
        if (mediaSession != null) {
            mediaSession.release();
            mediaSession = null;
        }
        stopService();
        queue = null;
        currentIndex = -1;
    }

    public void setCurrentSong(Song song, List<Song> queue) {
        setQueue(queue);
        currentIndex = queue.indexOf(song);
        if (currentIndex < 0)
            return;

        buildPlayer();
        List<MediaItem> items = new ArrayList<>();
        for (Song s : queue)
            items.add(createMediaItem(s));
        player.setMediaItems(items, currentIndex, 0);
        applyPlaybackMode();
        player.prepare();
        updateCurrentSongMetadata();
        notifySongChanged();
        updateServiceNotification();
    }

    public int getCurrentIndex() {
        return currentIndex;
    }

    public List<Song> getQueue() {
        return queue;
    }
}