package com.jaidimusic.app.service;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.Manifest;
import android.content.pm.PackageManager;
import android.media.MediaPlayer;
import android.media.audiofx.Visualizer;
import android.media.PlaybackParams;
import android.net.Uri;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.support.v4.media.MediaMetadataCompat;
import android.support.v4.media.session.MediaSessionCompat;
import android.support.v4.media.session.PlaybackStateCompat;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import com.jaidimusic.app.MainActivity;
import com.jaidimusic.app.R;
import com.jaidimusic.app.data.MediaScannerHelper;
import com.jaidimusic.app.model.SongItem;
import com.jaidimusic.app.widget.JaidiCompactWidgetProvider;
import com.jaidimusic.app.widget.JaidiWideWidgetProvider;

import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MusicPlaybackService extends Service {
    public static final String CHANNEL_ID = "jaidi_music_playback";
    public static final int NOTIFICATION_ID = 1001;
    public static final String ACTION_PLAY_PAUSE = "com.jaidimusic.action.PLAY_PAUSE";
    public static final String ACTION_NEXT = "com.jaidimusic.action.NEXT";
    public static final String ACTION_PREV = "com.jaidimusic.action.PREV";
    public static final String ACTION_STOP = "com.jaidimusic.action.STOP";

    public static final String KEY_SPEED = "playback_speed";
    public static final String KEY_PITCH = "playback_pitch";
    public static final String KEY_CROSSFADE_SEC = "crossfade_sec";
    public static final String KEY_GAPLESS = "gapless_enabled";
    public static final String KEY_HEADSET_AUTO_PAUSE = "headset_auto_pause";
    public static final String KEY_HEADSET_AUTO_RESUME = "headset_auto_resume";

    public interface PlaybackListener {
        void onStateChanged();
    }

    public interface VisualizerListener {
        void onBands(float[] bands);
    }

    public class LocalBinder extends Binder {
        public MusicPlaybackService getService() {
            return MusicPlaybackService.this;
        }
    }

    private final IBinder binder = new LocalBinder();
    private final ExecutorService artExecutor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Random random = new Random();

    private MediaPlayer mediaPlayer;
    private MediaSessionCompat mediaSession;
    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;

    private final List<SongItem> queue = new ArrayList<>();
    private int currentIndex = -1;
    private boolean shuffle = false;
    private String repeatMode = "all"; // "off" | "all" | "one"
    private boolean isPrepared = false;
    private PlaybackListener listener;
    private VisualizerListener visualizerListener;
    private Visualizer visualizer;
    private long lastVisualizerPushMs = 0L;

    private Bitmap currentArtBitmap = null;
    private String currentArtPath = null;

    // Pro audio & headset options
    private float playbackSpeed = 1.0f;
    private float playbackPitch = 1.0f;
    private int crossfadeSeconds = 0;
    private boolean gaplessEnabled = true;
    private boolean headsetAutoPause = true;
    private boolean headsetAutoResume = false;
    private boolean pausedByDisconnect = false;
    private boolean receiverRegistered = false;

    private final BroadcastReceiver headsetReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || intent.getAction() == null) return;
            String action = intent.getAction();
            if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(action)) {
                if (headsetAutoPause && isPlaying()) {
                    pausedByDisconnect = true;
                    pause();
                }
            } else if (Intent.ACTION_HEADSET_PLUG.equals(action)) {
                int state = intent.getIntExtra("state", -1);
                if (state == 1 && headsetAutoResume && pausedByDisconnect && !isPlaying()) {
                    pausedByDisconnect = false;
                    resume();
                } else if (state == 0 && headsetAutoPause && isPlaying()) {
                    pausedByDisconnect = true;
                    pause();
                }
            } else if (BluetoothDevice.ACTION_ACL_CONNECTED.equals(action)) {
                if (headsetAutoResume && pausedByDisconnect && !isPlaying()) {
                    pausedByDisconnect = false;
                    mainHandler.postDelayed(() -> {
                        if (!isPlaying()) resume();
                    }, 900);
                }
            }
        }
    };

    private final AudioManager.OnAudioFocusChangeListener focusListener = change -> {
        if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            if (isPlaying()) pause();
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        loadAudioPrefs();
        createNotificationChannel();
        mediaSession = new MediaSessionCompat(this, "JaidiMusicSession");
        mediaSession.setCallback(new MediaSessionCompat.Callback() {
            @Override
            public void onPlay() { resume(); }
            @Override
            public void onPause() { pause(); }
            @Override
            public void onSkipToNext() { playNext(); }
            @Override
            public void onSkipToPrevious() { playPrevious(); }
            @Override
            public void onSeekTo(long pos) { seekTo(pos); }
        });
        mediaSession.setActive(true);

        try {
            IntentFilter filter = new IntentFilter();
            filter.addAction(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
            filter.addAction(Intent.ACTION_HEADSET_PLUG);
            filter.addAction(BluetoothDevice.ACTION_ACL_CONNECTED);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(headsetReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(headsetReceiver, filter);
            }
            receiverRegistered = true;
        } catch (Exception ignored) {}
    }

    private void loadAudioPrefs() {
        SharedPreferences sp = getSharedPreferences(MediaScannerHelper.PREFS_NAME, MODE_PRIVATE);
        playbackSpeed = clamp(sp.getFloat(KEY_SPEED, 1.0f), 0.5f, 2.0f);
        playbackPitch = clamp(sp.getFloat(KEY_PITCH, 1.0f), 0.5f, 2.0f);
        crossfadeSeconds = Math.max(0, Math.min(6, sp.getInt(KEY_CROSSFADE_SEC, 0)));
        gaplessEnabled = sp.getBoolean(KEY_GAPLESS, true);
        headsetAutoPause = sp.getBoolean(KEY_HEADSET_AUTO_PAUSE, true);
        headsetAutoResume = sp.getBoolean(KEY_HEADSET_AUTO_RESUME, false);
    }

    private float clamp(float val, float min, float max) {
        return Math.max(min, Math.min(max, val));
    }

    public void updateAudioParams(float speed, float pitch, int crossfadeSec, boolean gapless) {
        playbackSpeed = clamp(speed, 0.5f, 2.0f);
        playbackPitch = clamp(pitch, 0.5f, 2.0f);
        crossfadeSeconds = Math.max(0, Math.min(6, crossfadeSec));
        gaplessEnabled = gapless;
        applyPlaybackParams();
    }

    public void updateHeadsetOptions(boolean autoPause, boolean autoResume) {
        headsetAutoPause = autoPause;
        headsetAutoResume = autoResume;
    }

    private void applyPlaybackParams() {
        if (mediaPlayer == null || !isPrepared) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                PlaybackParams params = mediaPlayer.getPlaybackParams();
                if (params == null) params = new PlaybackParams();
                params.setSpeed(playbackSpeed);
                params.setPitch(playbackPitch);
                mediaPlayer.setPlaybackParams(params);
            } catch (Exception ignored) {}
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && intent.getAction() != null) {
            switch (intent.getAction()) {
                case ACTION_PLAY_PAUSE:
                    togglePlayPause();
                    break;
                case ACTION_NEXT:
                    playNext();
                    break;
                case ACTION_PREV:
                    playPrevious();
                    break;
                case ACTION_STOP:
                    pause();
                    stopForeground(true);
                    stopSelf();
                    break;
            }
        }
        return START_NOT_STICKY;
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    public void setListener(PlaybackListener listener) {
        this.listener = listener;
    }

    public void setVisualizerListener(VisualizerListener l) {
        this.visualizerListener = l;
        if (l == null) {
            releaseVisualizer();
        } else if (isPlaying()) {
            attachVisualizer();
        }
    }

    public void startVisualizerIfPermitted() {
        if (isPlaying() && visualizer == null) {
            attachVisualizer();
        }
    }

    private void attachVisualizer() {
        releaseVisualizer();
        if (mediaPlayer == null || !isPrepared || visualizerListener == null) return;
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            return;
        }
        try {
            int sessionId = mediaPlayer.getAudioSessionId();
            if (sessionId <= 0) return;
            visualizer = new Visualizer(sessionId);
            int[] range = Visualizer.getCaptureSizeRange();
            int captureSize = Math.max(range[0], Math.min(128, range[1]));
            visualizer.setCaptureSize(captureSize);
            int rate = Math.min(Visualizer.getMaxCaptureRate(), 25000);
            visualizer.setDataCaptureListener(new Visualizer.OnDataCaptureListener() {
                @Override
                public void onWaveFormDataCapture(Visualizer v, byte[] waveform, int samplingRate) {}

                @Override
                public void onFftDataCapture(Visualizer v, byte[] fft, int samplingRate) {
                    VisualizerListener vl = visualizerListener;
                    if (vl == null || fft == null || fft.length < 4) return;
                    long now = System.currentTimeMillis();
                    if (now - lastVisualizerPushMs < 35L) return;
                    lastVisualizerPushMs = now;
                    int binCount = Math.max(1, (fft.length / 2) - 1);
                    float[] bands = new float[44];
                    for (int i = 0; i < 44; i++) {
                        int k = 1 + Math.min(binCount - 1, (int) ((i / 44.0) * binCount * 0.85));
                        int re = fft[2 * k];
                        int im = fft[2 * k + 1];
                        double mag = Math.hypot(re, im);
                        double norm = Math.min(1.0, mag / 64.0);
                        bands[i] = (float) Math.pow(norm, 0.72);
                    }
                    vl.onBands(bands);
                }
            }, rate, false, true);
            visualizer.setEnabled(mediaPlayer.isPlaying());
        } catch (Throwable ignored) {
            releaseVisualizer();
        }
    }

    private void setVisualizerEnabled(boolean enabled) {
        if (visualizer != null) {
            try {
                visualizer.setEnabled(enabled);
            } catch (Throwable ignored) {}
        } else if (enabled) {
            attachVisualizer();
        }
    }

    private void releaseVisualizer() {
        if (visualizer != null) {
            try {
                visualizer.setEnabled(false);
            } catch (Throwable ignored) {}
            try {
                visualizer.release();
            } catch (Throwable ignored) {}
            visualizer = null;
        }
    }

    private void notifyListener() {
        if (listener != null) listener.onStateChanged();
    }

    public void setQueueAndPlay(List<SongItem> newQueue, int startIndex) {
        if (newQueue == null || newQueue.isEmpty()) return;
        queue.clear();
        queue.addAll(newQueue);
        currentIndex = Math.max(0, Math.min(startIndex, queue.size() - 1));
        playCurrent();
    }

    public SongItem getCurrentSong() {
        if (currentIndex >= 0 && currentIndex < queue.size()) {
            return queue.get(currentIndex);
        }
        return null;
    }

    public void updateSongMetadata(String filePath, String title, String artist, String album, long lastModified) {
        for (SongItem item : queue) {
            if (filePath != null && filePath.equals(item.filePath)) {
                item.title = title;
                item.artist = artist;
                item.album = album;
                item.lastModified = lastModified;
            }
        }
        SongItem cur = getCurrentSong();
        if (cur != null && filePath != null && filePath.equals(cur.filePath)) {
            currentArtPath = null;
            loadArtworkForNotificationAsync(cur);
        }
        notifyListener();
    }

    private void playCurrent() {
        SongItem song = getCurrentSong();
        if (song == null) return;
        pausedByDisconnect = false;
        releasePlayer();
        isPrepared = false;
        requestAudioFocus();
        MediaScannerHelper.incrementPlayCount(this, song.filePath);
        song.playCount += 1;

        mediaPlayer = new MediaPlayer();
        mediaPlayer.setWakeMode(getApplicationContext(), PowerManager.PARTIAL_WAKE_LOCK);
        mediaPlayer.setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build());
        try {
            if (song.filePath.startsWith("content://")) {
                mediaPlayer.setDataSource(this, Uri.parse(song.filePath));
            } else {
                File f = new File(song.filePath);
                if (f.exists() && f.canRead()) {
                    mediaPlayer.setDataSource(song.filePath);
                } else {
                    String uriStr = (song.contentUri != null && !song.contentUri.isEmpty())
                            ? song.contentUri
                            : MediaScannerHelper.lookupContentUri(song.filePath);
                    if (uriStr != null) {
                        mediaPlayer.setDataSource(this, Uri.parse(uriStr));
                    } else {
                        mediaPlayer.setDataSource(song.filePath);
                    }
                }
            }

            mediaPlayer.setOnPreparedListener(mp -> {
                isPrepared = true;
                if (crossfadeSeconds > 0) {
                    mp.setVolume(0.05f, 0.05f);
                    mp.start();
                    fadeInPlayer(mp, crossfadeSeconds * 350L);
                } else {
                    mp.setVolume(1f, 1f);
                    mp.start();
                }
                applyPlaybackParams();
                attachVisualizer();
                updateNotificationAndSession();
                notifyListener();
            });
            mediaPlayer.setOnCompletionListener(mp -> handleTrackCompleted());
            mediaPlayer.setOnErrorListener((mp, what, extra) -> {
                isPrepared = false;
                notifyListener();
                return true;
            });
            mediaPlayer.prepareAsync();
            updateNotificationAndSession();
            loadArtworkForNotificationAsync(song);
            notifyListener();
        } catch (Exception ignored) {
            releasePlayer();
            notifyListener();
        }
    }

    private void fadeInPlayer(MediaPlayer mp, long totalMs) {
        final int steps = 10;
        final long stepDelay = Math.max(40L, totalMs / steps);
        for (int i = 1; i <= steps; i++) {
            final float vol = (float) i / steps;
            mainHandler.postDelayed(() -> {
                try {
                    if (mp == mediaPlayer && isPrepared) mp.setVolume(vol, vol);
                } catch (Exception ignored) {}
            }, i * stepDelay);
        }
    }

    private void handleTrackCompleted() {
        if (queue.isEmpty()) return;
        if ("one".equals(repeatMode)) {
            seekTo(0);
            resume();
            return;
        }
        if ("off".equals(repeatMode) && !shuffle && currentIndex >= queue.size() - 1) {
            pause();
            return;
        }
        playNext();
    }

    public void togglePlayPause() {
        if (mediaPlayer == null) {
            if (!queue.isEmpty()) {
                if (currentIndex < 0) currentIndex = 0;
                playCurrent();
            }
            return;
        }
        if (isPlaying()) pause();
        else resume();
    }

    public void pause() {
        if (mediaPlayer != null && isPrepared && mediaPlayer.isPlaying()) {
            mediaPlayer.pause();
        }
        setVisualizerEnabled(false);
        updateNotificationAndSession();
        notifyListener();
    }

    public void resume() {
        if (mediaPlayer != null && isPrepared) {
            requestAudioFocus();
            mediaPlayer.start();
            applyPlaybackParams();
            setVisualizerEnabled(true);
            updateNotificationAndSession();
            notifyListener();
        } else if (!queue.isEmpty()) {
            if (currentIndex < 0) currentIndex = 0;
            playCurrent();
        }
    }

    public void playNext() {
        if (queue.isEmpty()) return;
        if (shuffle && queue.size() > 1) {
            int nextIdx = random.nextInt(queue.size());
            if (nextIdx == currentIndex) nextIdx = (nextIdx + 1) % queue.size();
            currentIndex = nextIdx;
        } else {
            currentIndex = (currentIndex + 1) % queue.size();
        }
        playCurrent();
    }

    public void playPrevious() {
        if (queue.isEmpty()) return;
        if (getCurrentPositionMs() > 4000L) {
            seekTo(0);
            return;
        }
        currentIndex = currentIndex <= 0 ? queue.size() - 1 : currentIndex - 1;
        playCurrent();
    }

    public void seekTo(long posMs) {
        if (mediaPlayer != null && isPrepared) {
            try {
                mediaPlayer.seekTo((int) Math.max(0L, posMs));
                updateNotificationAndSession();
                notifyListener();
            } catch (Exception ignored) {}
        }
    }

    public void setShuffle(boolean enabled) {
        this.shuffle = enabled;
        notifyListener();
    }

    public void setRepeatMode(String mode) {
        if ("off".equals(mode) || "all".equals(mode) || "one".equals(mode)) {
            this.repeatMode = mode;
        }
        notifyListener();
    }

    public boolean isPlaying() {
        try {
            return mediaPlayer != null && isPrepared && mediaPlayer.isPlaying();
        } catch (Exception ignored) {
            return false;
        }
    }

    public long getCurrentPositionMs() {
        try {
            if (mediaPlayer != null && isPrepared) return Math.max(0L, mediaPlayer.getCurrentPosition());
        } catch (Exception ignored) {}
        return 0L;
    }

    public long getDurationMs() {
        try {
            if (mediaPlayer != null && isPrepared) {
                int d = mediaPlayer.getDuration();
                if (d > 0) return d;
            }
        } catch (Exception ignored) {}
        SongItem cur = getCurrentSong();
        return cur != null ? Math.max(1000L, cur.durationMs) : 0L;
    }

    public JSONObject buildStateJson() {
        JSONObject obj = new JSONObject();
        try {
            SongItem cur = getCurrentSong();
            if (cur != null) obj.put("filePath", cur.filePath);
            else obj.put("filePath", JSONObject.NULL);
            obj.put("isPlaying", isPlaying());
            obj.put("positionMs", getCurrentPositionMs());
            obj.put("durationMs", getDurationMs());
            obj.put("shuffle", shuffle);
            obj.put("repeatMode", repeatMode);
        } catch (Exception ignored) {}
        return obj;
    }

    private void loadArtworkForNotificationAsync(SongItem song) {
        final String path = song.filePath;
        if (path != null && path.equals(currentArtPath)) return;
        currentArtBitmap = null;
        currentArtPath = path;
        artExecutor.execute(() -> {
            byte[] bytes = MediaScannerHelper.extractEmbeddedArtwork(this, path);
            Bitmap bmp = null;
            if (bytes != null && bytes.length > 0) {
                BitmapFactory.Options bounds = new BitmapFactory.Options();
                bounds.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
                int sample = 1;
                while (bounds.outWidth / sample > 512 || bounds.outHeight / sample > 512) {
                    sample *= 2;
                }
                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inSampleSize = sample;
                bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
            }
            if (path != null && path.equals(currentArtPath)) {
                currentArtBitmap = bmp;
                updateNotificationAndSession();
            }
        });
    }

    private void updateNotificationAndSession() {
        SongItem song = getCurrentSong();
        if (song == null) return;
        boolean playing = isPlaying();
        long pos = getCurrentPositionMs();
        long dur = getDurationMs();

        // Update Lock Screen & System Media Controls with live seekbar position & speed
        PlaybackStateCompat state = new PlaybackStateCompat.Builder()
                .setActions(
                        PlaybackStateCompat.ACTION_PLAY
                                | PlaybackStateCompat.ACTION_PAUSE
                                | PlaybackStateCompat.ACTION_PLAY_PAUSE
                                | PlaybackStateCompat.ACTION_SKIP_TO_NEXT
                                | PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS
                                | PlaybackStateCompat.ACTION_SEEK_TO
                )
                .setState(
                        playing ? PlaybackStateCompat.STATE_PLAYING : PlaybackStateCompat.STATE_PAUSED,
                        pos,
                        playing ? playbackSpeed : 0f
                )
                .build();
        mediaSession.setPlaybackState(state);

        MediaMetadataCompat.Builder metaBuilder = new MediaMetadataCompat.Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, song.title)
                .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, song.artist)
                .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, song.album)
                .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, dur);
        if (currentArtBitmap != null) {
            metaBuilder.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, currentArtBitmap);
        }
        mediaSession.setMetadata(metaBuilder.build());

        // Sync Home Screen AppWidgets
        JaidiCompactWidgetProvider.updateAllWidgets(this, song.title, song.artist, currentArtBitmap, playing);
        JaidiWideWidgetProvider.updateAllWidgets(this, song.title, song.artist, currentArtBitmap, playing);

        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent contentPi = PendingIntent.getActivity(
                this, 0, openIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );

        if (mediaSession == null) return;
        NotificationCompat.Builder nb = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_headphones_logo)
                .setContentTitle(song.title)
                .setContentText(song.artist)
                .setSubText("JAIDI MUSIC")
                .setContentIntent(contentPi)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setOngoing(playing)
                .setOnlyAlertOnce(true)
                .setLargeIcon(currentArtBitmap)
                .addAction(R.drawable.ic_prev_white, "Previous", serviceActionIntent(ACTION_PREV, 1))
                .addAction(playing ? R.drawable.ic_pause : R.drawable.ic_play,
                        playing ? "Pause" : "Play", serviceActionIntent(ACTION_PLAY_PAUSE, 2))
                .addAction(R.drawable.ic_next_white, "Next", serviceActionIntent(ACTION_NEXT, 3))
                .setStyle(new androidx.media.app.NotificationCompat.MediaStyle()
                        .setMediaSession(mediaSession.getSessionToken())
                        .setShowActionsInCompactView(0, 1, 2));

        Notification notification = nb.build();
        try {
            if (playing) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
                } else {
                    startForeground(NOTIFICATION_ID, notification);
                }
            } else {
                NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null) nm.notify(NOTIFICATION_ID, notification);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    stopForeground(STOP_FOREGROUND_DETACH);
                } else {
                    stopForeground(false);
                }
            }
        } catch (Exception ignored) {}
    }

    private PendingIntent serviceActionIntent(String action, int reqCode) {
        Intent i = new Intent(this, MusicPlaybackService.class);
        i.setAction(action);
        return PendingIntent.getService(
                this, reqCode, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID,
                    "JAIDI MUSIC Playback",
                    NotificationManager.IMPORTANCE_LOW
            );
            ch.setShowBadge(false);
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(ch);
        }
    }

    private void requestAudioFocus() {
        if (audioManager == null) return;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                        .setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                                .build())
                        .setOnAudioFocusChangeListener(focusListener)
                        .build();
                audioManager.requestAudioFocus(focusRequest);
            } else {
                audioManager.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
            }
        } catch (Exception ignored) {}
    }

    private void releasePlayer() {
        releaseVisualizer();
        if (mediaPlayer != null) {
            try {
                if (mediaPlayer.isPlaying()) mediaPlayer.stop();
            } catch (Exception ignored) {}
            try {
                mediaPlayer.release();
            } catch (Exception ignored) {}
            mediaPlayer = null;
        }
        isPrepared = false;
    }


    private void clearNotificationAndSession() {
        try {
            if (mediaSession != null) {
                PlaybackStateCompat noneState = new PlaybackStateCompat.Builder()
                        .setState(PlaybackStateCompat.STATE_NONE, 0L, 0f)
                        .build();
                mediaSession.setPlaybackState(noneState);
                mediaSession.setActive(false);
            }
        } catch (Exception ignored) {}
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                stopForeground(true);
            }
        } catch (Exception ignored) {}
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(NOTIFICATION_ID);
        } catch (Exception ignored) {}
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        super.onTaskRemoved(rootIntent);
        if (!isPlaying()) {
            clearNotificationAndSession();
            stopSelf();
        }
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        if (receiverRegistered) {
            try {
                unregisterReceiver(headsetReceiver);
            } catch (Exception ignored) {}
            receiverRegistered = false;
        }
        mainHandler.removeCallbacksAndMessages(null);
        releasePlayer();
        clearNotificationAndSession();
        if (mediaSession != null) {
            mediaSession.release();
            mediaSession = null;
        }
        artExecutor.shutdownNow();
    }
}
