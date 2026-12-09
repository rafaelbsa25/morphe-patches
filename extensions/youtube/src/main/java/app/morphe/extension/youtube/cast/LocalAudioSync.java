/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.cast;

/**
 * Decides how the local audio follows the Cast device. Has no Android dependencies, so it is unit tested.
 * <p>
 * The Cast receiver sends a media status only when its state changes (play, pause, seek, buffering, rate),
 * so the remote position between statuses is extrapolated from the last status and the time it arrived.
 * The Cast device stays the reference: the local player is moved toward it, never the other way.
 * <p>
 * Small drift is corrected by playing slightly faster or slower, which is inaudible. Only large drift
 * causes a seek, and seeks are rate limited so a slow network cannot cause a seek loop.
 */
final class LocalAudioSync {

    enum RemoteState {
        IDLE,
        BUFFERING,
        PLAYING,
        PAUSED;

        static RemoteState parse(String playerState) {
            if (playerState == null) {
                return IDLE;
            }
            return switch (playerState) {
                case "PLAYING" -> PLAYING;
                case "PAUSED" -> PAUSED;
                case "BUFFERING", "LOADING" -> BUFFERING;
                default -> IDLE;
            };
        }
    }

    /**
     * What the local player should do now.
     *
     * @param play         If the local player should be playing.
     * @param seekToMillis Position to seek to, or -1 for no seek.
     * @param speed        Playback speed to apply while playing.
     */
    record Action(boolean play, long seekToMillis, float speed) {
        boolean seeks() {
            return seekToMillis >= 0;
        }
    }

    /**
     * Drift above which the local player seeks.
     */
    static final long SEEK_THRESHOLD_MILLIS = 1000;
    /**
     * Drift below which nothing is corrected.
     */
    static final long TOLERANCE_MILLIS = 80;
    /**
     * Drift above which a paused local player is moved to the paused remote position.
     */
    static final long PAUSED_SEEK_THRESHOLD_MILLIS = 250;
    /**
     * Shortest time between two seeks while playing.
     */
    static final long SEEK_COOLDOWN_MILLIS = 3000;
    /**
     * Largest change of speed to correct drift, as a fraction of the remote speed.
     */
    static final float MAX_SPEED_CORRECTION = 0.05f;
    /**
     * Speed correction per second of drift.
     */
    private static final float SPEED_CORRECTION_PER_SECOND = 0.1f;

    private RemoteState state = RemoteState.IDLE;
    private double remoteSeconds;
    private float remoteSpeed = 1;
    private long statusReceivedMillis;
    private boolean hasStatus;
    private long lastSeekMillis = Long.MIN_VALUE / 2;

    /**
     * A media status of the Cast device.
     *
     * @param currentSeconds The remote position, or NaN if the status has none.
     * @param speed          The remote playback rate, or NaN if the status has none.
     * @param nowMillis      Monotonic time the status arrived.
     */
    void onRemoteStatus(String playerState, double currentSeconds, double speed, long nowMillis) {
        if (!Double.isNaN(currentSeconds)) {
            remoteSeconds = currentSeconds;
            statusReceivedMillis = nowMillis;
            hasStatus = true;
        } else if (hasStatus) {
            // Keep the position extrapolated with the previous state as the new base.
            remoteSeconds = remotePositionMillis(nowMillis) / 1000.0;
            statusReceivedMillis = nowMillis;
        }
        state = RemoteState.parse(playerState);
        if (!Double.isNaN(speed) && speed > 0) {
            remoteSpeed = (float) speed;
        }
    }

    boolean hasStatus() {
        return hasStatus;
    }

    RemoteState state() {
        return state;
    }

    /**
     * The extrapolated position of the Cast device.
     */
    long remotePositionMillis(long nowMillis) {
        double seconds = remoteSeconds;
        if (state == RemoteState.PLAYING) {
            seconds += (nowMillis - statusReceivedMillis) / 1000.0 * remoteSpeed;
        }
        return Math.max(0, Math.round(seconds * 1000));
    }

    /**
     * @param localMillis  Position of the local player.
     * @param localPlaying If the local player is playing.
     */
    Action decide(long localMillis, boolean localPlaying, long nowMillis) {
        if (!hasStatus) {
            return new Action(false, -1, 1);
        }
        final long remote = remotePositionMillis(nowMillis);
        final long drift = localMillis - remote;

        if (state != RemoteState.PLAYING) {
            // Paused, buffering or idle: hold, and line up for when the Cast device plays again.
            final boolean seek = Math.abs(drift) > PAUSED_SEEK_THRESHOLD_MILLIS;
            return new Action(false, seek ? remote : -1, remoteSpeed);
        }

        // A local player that is not playing yet starts at the remote position.
        if (!localPlaying) {
            final boolean seek = Math.abs(drift) > TOLERANCE_MILLIS;
            if (seek) {
                lastSeekMillis = nowMillis;
            }
            return new Action(true, seek ? remote : -1, remoteSpeed);
        }

        if (Math.abs(drift) > SEEK_THRESHOLD_MILLIS && nowMillis - lastSeekMillis >= SEEK_COOLDOWN_MILLIS) {
            lastSeekMillis = nowMillis;
            return new Action(true, remote, remoteSpeed);
        }

        if (Math.abs(drift) <= TOLERANCE_MILLIS) {
            return new Action(true, -1, remoteSpeed);
        }

        // Ahead: slower. Behind: faster. Proportional to the drift, limited to a few percent.
        float correction = drift / 1000f * SPEED_CORRECTION_PER_SECOND;
        correction = Math.max(-MAX_SPEED_CORRECTION, Math.min(MAX_SPEED_CORRECTION, correction));
        return new Action(true, -1, remoteSpeed * (1 - correction));
    }

    void reset() {
        state = RemoteState.IDLE;
        remoteSeconds = 0;
        remoteSpeed = 1;
        statusReceivedMillis = 0;
        hasStatus = false;
        lastSeekMillis = Long.MIN_VALUE / 2;
    }
}
