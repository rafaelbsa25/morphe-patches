/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.cast;

import static app.morphe.extension.shared.StringRef.str;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioAttributes;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaDataSource;
import android.media.MediaPlayer;
import android.media.PlaybackParams;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;

import androidx.annotation.Nullable;

import org.json.JSONObject;

import java.io.IOException;

import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.Utils;
import app.morphe.extension.youtube.patches.LocalAudioOutputPatch;

/**
 * Plays the audio of the video that is cast without ads on this device too, following the Cast device.
 * <p>
 * The app has only one player director at a time: when a Cast session connects, its playback service
 * replaces the local director with the remote (MDX) director, so the app's own player cannot keep playing.
 * While casting without ads, this device already fetches the streams of the video and serves them to the
 * Cast device, so the same audio stream is played here with the platform {@link MediaPlayer}.
 * No library is added, no media session is created (the cast already has one), and the Cast device
 * and the app's player are never touched.
 * <p>
 * All player work happens on one background thread.
 */
public final class LocalAudioOutput {

    private static final long TICK_MILLIS = 1000;
    private static final long IDLE_TICK_MILLIS = 5000;
    private static final int MAX_RETRIES = 3;
    private static final long RETRY_DELAY_MILLIS = 2000;
    private static final float DUCK_VOLUME = 0.2f;
    private static final float SPEED_EPSILON = 0.002f;

    private static final AudioAttributes ATTRIBUTES = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
            .build();

    @Nullable
    private static Handler handler;

    // Fields below are only accessed on the handler thread.
    private static final LocalAudioSync sync = new LocalAudioSync();
    @Nullable
    private static Context context;
    @Nullable
    private static CastStreams streams;
    private static boolean castActive;
    private static boolean failed;
    private static int retries;
    @Nullable
    private static MediaPlayer player;
    @Nullable
    private static LocalAudioRangeCache cache;
    private static boolean prepared;
    private static float appliedSpeed = 1;

    @Nullable
    private static AudioFocusRequest focusRequest;
    private static boolean hasFocus;
    private static boolean focusLostPermanently;
    private static boolean outputSuspended;
    private static boolean listenersRegistered;

    private LocalAudioOutput() {
    }

    private static synchronized Handler handler() {
        if (handler == null) {
            HandlerThread thread = new HandlerThread("Morphe local audio");
            thread.start();
            handler = new Handler(thread.getLooper());
        }
        return handler;
    }

    private static void post(Runnable runnable) {
        handler().post(() -> {
            try {
                runnable.run();
            } catch (Exception ex) {
                Logger.printException(() -> "Local audio failure", ex);
            }
        });
    }

    // region Calls from CastAdFreeService.

    /**
     * Called when the Cast device plays a newly loaded video.
     */
    static void onVideoPlaying(Context serviceContext, CastStreams videoStreams) {
        if (!LocalAudioOutputPatch.isPatchIncluded()) {
            return;
        }
        final Context appContext = serviceContext.getApplicationContext();
        post(() -> {
            context = appContext;
            streams = videoStreams;
            castActive = true;
            failed = false;
            retries = 0;
            focusLostPermanently = false;
            // The sync keeps the statuses that arrived while the video loaded: the last one is of this video,
            // as the cast waits until the Cast device plays it.
            releasePlayer();
            scheduleTick(0);
        });
    }

    /**
     * Called on the reader thread of the cast with each media status of the Cast device.
     */
    static void onMediaStatus(JSONObject status) {
        if (!LocalAudioOutputPatch.isPatchIncluded()) {
            return;
        }
        final String state = status.optString("playerState");
        final double seconds = status.has("currentTime") ? status.optDouble("currentTime") : Double.NaN;
        final double speed = status.has("playbackRate") ? status.optDouble("playbackRate") : Double.NaN;
        final long now = SystemClock.elapsedRealtime();
        post(() -> {
            // Kept even before the video plays, as the Cast device reports it while it loads.
            final boolean wasPlaying = sync.state() == LocalAudioSync.RemoteState.PLAYING;
            sync.onRemoteStatus(state, seconds, speed, now);
            // Playing again on the Cast device is a request to hear it again after another app took the audio.
            if (!wasPlaying && sync.state() == LocalAudioSync.RemoteState.PLAYING) {
                focusLostPermanently = false;
            }
            applySync();
        });
    }

    /**
     * Called when the cast ends or is replaced. The Cast device is not affected.
     */
    static void stop() {
        if (handler == null) {
            return;
        }
        post(() -> {
            castActive = false;
            handler().removeCallbacks(tick);
            sync.reset();
            releasePlayer();
            abandonFocus();
            unregisterListeners();
            streams = null;
            context = null;
        });
    }

    // endregion

    private static final Runnable tick = () -> {
        try {
            onTick();
        } catch (Exception ex) {
            Logger.printException(() -> "Local audio tick failure", ex);
        }
    };

    private static void scheduleTick(long delayMillis) {
        handler().removeCallbacks(tick);
        handler().postDelayed(tick, delayMillis);
    }

    private static void onTick() {
        if (!castActive) {
            return;
        }
        // The setting applies without restarting the app or the cast.
        final boolean enabled = LocalAudioOutputPatch.isEnabled();
        if (!enabled) {
            if (player != null) {
                Logger.printDebug(() -> "Local audio turned off");
                releasePlayer();
                abandonFocus();
                unregisterListeners();
            }
            scheduleTick(IDLE_TICK_MILLIS);
            return;
        }
        if (player == null && !failed && streams != null) {
            startPlayer();
        }
        applySync();
        scheduleTick(TICK_MILLIS);
    }

    private static void startPlayer() {
        CastStreams videoStreams = streams;
        Context appContext = context;
        if (videoStreams == null || appContext == null) {
            return;
        }
        @Nullable CastStreams.Stream audio = videoStreams.progressiveAudio();
        if (audio == null) {
            // Every stream the cast plays has an AAC audio stream in practice, but it is not guaranteed.
            Logger.printInfo(() -> "No AAC audio stream for local audio: " + videoStreams.streams);
            failed = true;
            Utils.showToastLong(str("morphe_local_audio_output_unavailable"));
            return;
        }
        Logger.printDebug(() -> "Local audio starts with stream " + audio);

        CastStreamServer.Source source = CastStreamServer.stream(audio, videoStreams.userAgent);
        LocalAudioRangeCache rangeCache = new LocalAudioRangeCache(source::write, audio.contentLength);
        MediaPlayer mediaPlayer = new MediaPlayer();
        cache = rangeCache;
        player = mediaPlayer;
        prepared = false;
        appliedSpeed = 1;
        registerListeners(appContext);
        try {
            mediaPlayer.setAudioAttributes(ATTRIBUTES);
            mediaPlayer.setDataSource(new RangeCacheDataSource(rangeCache));
            mediaPlayer.setOnPreparedListener(mp -> {
                if (mp != player) {
                    return;
                }
                prepared = true;
                retries = 0;
                applySync();
            });
            mediaPlayer.setOnErrorListener((mp, what, extra) -> {
                if (mp == player) {
                    onPlayerError("what=" + what + " extra=" + extra);
                }
                return true;
            });
            // Listeners are called on this thread, as it has a looper and created the player.
            mediaPlayer.prepareAsync();
        } catch (RuntimeException ex) {
            Logger.printException(() -> "Could not start local audio", ex);
            onPlayerError(ex.toString());
        }
    }

    private static void onPlayerError(String reason) {
        Logger.printInfo(() -> "Local audio error: " + reason);
        releasePlayer();
        retries++;
        if (retries > MAX_RETRIES) {
            failed = true;
            Utils.showToastLong(str("morphe_local_audio_output_failed"));
            return;
        }
        // The next tick starts the player again, at the remote position.
        scheduleTick(RETRY_DELAY_MILLIS * retries);
    }

    private static void releasePlayer() {
        MediaPlayer mediaPlayer = player;
        player = null;
        prepared = false;
        if (mediaPlayer != null) {
            try {
                mediaPlayer.release();
            } catch (RuntimeException ex) {
                Logger.printInfo(() -> "Could not release local audio player", ex);
            }
        }
        LocalAudioRangeCache rangeCache = cache;
        cache = null;
        if (rangeCache != null) {
            rangeCache.close();
        }
    }

    /**
     * Moves the local player toward the Cast device.
     */
    private static void applySync() {
        MediaPlayer mediaPlayer = player;
        if (mediaPlayer == null || !prepared) {
            return;
        }
        final boolean localPlaying = mediaPlayer.isPlaying();
        LocalAudioSync.Action action = sync.decide(mediaPlayer.getCurrentPosition(), localPlaying,
                SystemClock.elapsedRealtime());

        final boolean play = action.play() && canPlay();
        if (action.seeks()) {
            mediaPlayer.seekTo(action.seekToMillis(), MediaPlayer.SEEK_CLOSEST);
        }
        if (play) {
            if (!localPlaying) {
                mediaPlayer.start();
            }
            // Setting the speed of a paused player starts it, so the speed is only set while playing.
            if (Math.abs(action.speed() - appliedSpeed) > SPEED_EPSILON) {
                try {
                    mediaPlayer.setPlaybackParams(new PlaybackParams().setSpeed(action.speed()).setPitch(1f));
                    appliedSpeed = action.speed();
                } catch (RuntimeException ex) {
                    // Some devices do not support every speed. Seeks still correct the drift.
                    Logger.printInfo(() -> "Could not set local audio speed " + action.speed(), ex);
                }
            }
        } else if (localPlaying) {
            mediaPlayer.pause();
        }
    }

    // region Audio focus and output devices.

    private static boolean canPlay() {
        if (outputSuspended || focusLostPermanently) {
            return false;
        }
        return hasFocus || requestFocus();
    }

    private static boolean requestFocus() {
        AudioManager audioManager = audioManager();
        if (audioManager == null) {
            return false;
        }
        if (focusRequest == null) {
            focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(ATTRIBUTES)
                    .setWillPauseWhenDucked(false)
                    .setOnAudioFocusChangeListener(LocalAudioOutput::onFocusChange, handler())
                    .build();
        }
        // Not granted during a phone call. The next tick asks again.
        hasFocus = audioManager.requestAudioFocus(focusRequest) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        return hasFocus;
    }

    private static void abandonFocus() {
        AudioManager audioManager = audioManager();
        if (audioManager != null && focusRequest != null) {
            audioManager.abandonAudioFocusRequest(focusRequest);
        }
        focusRequest = null;
        hasFocus = false;
    }

    private static void onFocusChange(int change) {
        MediaPlayer mediaPlayer = player;
        switch (change) {
            case AudioManager.AUDIOFOCUS_GAIN -> {
                hasFocus = true;
                if (mediaPlayer != null) {
                    mediaPlayer.setVolume(1, 1);
                }
                applySync();
            }
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                if (mediaPlayer != null) {
                    mediaPlayer.setVolume(DUCK_VOLUME, DUCK_VOLUME);
                }
            }
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                // Such as a phone call: resumes on gain.
                hasFocus = false;
                applySync();
            }
            case AudioManager.AUDIOFOCUS_LOSS -> {
                // Another app plays media. The Cast device keeps playing.
                hasFocus = false;
                focusLostPermanently = true;
                applySync();
                abandonFocus();
            }
            default -> {
            }
        }
    }

    private static final BroadcastReceiver noisyReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context receiverContext, Intent intent) {
            if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction())) {
                // Headphones removed: do not continue on the loudspeaker.
                Logger.printDebug(() -> "Local audio paused, headphones disconnected");
                outputSuspended = true;
                applySync();
            }
        }
    };

    private static final AudioDeviceCallback deviceCallback = new AudioDeviceCallback() {
        @Override
        public void onAudioDevicesAdded(AudioDeviceInfo[] addedDevices) {
            for (AudioDeviceInfo device : addedDevices) {
                if (device.isSink() && isHeadphones(device.getType())) {
                    if (outputSuspended) {
                        Logger.printDebug(() -> "Local audio resumes on " + device.getProductName());
                    }
                    outputSuspended = false;
                    applySync();
                    return;
                }
            }
        }
    };

    static boolean isHeadphones(int type) {
        return switch (type) {
            case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                 AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                 AudioDeviceInfo.TYPE_WIRED_HEADSET,
                 AudioDeviceInfo.TYPE_USB_HEADSET,
                 AudioDeviceInfo.TYPE_HEARING_AID,
                 AudioDeviceInfo.TYPE_BLE_HEADSET -> true;
            default -> false;
        };
    }

    private static void registerListeners(Context appContext) {
        if (listenersRegistered) {
            return;
        }
        IntentFilter filter = new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            appContext.registerReceiver(noisyReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            appContext.registerReceiver(noisyReceiver, filter);
        }
        AudioManager audioManager = audioManager();
        if (audioManager != null) {
            audioManager.registerAudioDeviceCallback(deviceCallback, handler());
        }
        listenersRegistered = true;
    }

    private static void unregisterListeners() {
        if (!listenersRegistered) {
            return;
        }
        listenersRegistered = false;
        outputSuspended = false;
        Context appContext = context != null ? context : Utils.getContext();
        if (appContext != null) {
            try {
                appContext.unregisterReceiver(noisyReceiver);
            } catch (IllegalArgumentException ex) {
                Logger.printInfo(() -> "Noisy receiver was not registered", ex);
            }
        }
        AudioManager audioManager = audioManager();
        if (audioManager != null) {
            audioManager.unregisterAudioDeviceCallback(deviceCallback);
        }
    }

    @Nullable
    private static AudioManager audioManager() {
        Context appContext = context != null ? context : Utils.getContext();
        return appContext == null ? null : appContext.getSystemService(AudioManager.class);
    }

    // endregion

    /**
     * Feeds the media framework from the range cache. The framework calls it on its own threads.
     */
    private static final class RangeCacheDataSource extends MediaDataSource {
        private final LocalAudioRangeCache rangeCache;

        RangeCacheDataSource(LocalAudioRangeCache rangeCache) {
            this.rangeCache = rangeCache;
        }

        @Override
        public int readAt(long position, byte[] buffer, int offset, int size) throws IOException {
            return rangeCache.readAt(position, buffer, offset, size);
        }

        @Override
        public long getSize() {
            return rangeCache.length();
        }

        @Override
        public void close() {
            rangeCache.close();
        }
    }
}
