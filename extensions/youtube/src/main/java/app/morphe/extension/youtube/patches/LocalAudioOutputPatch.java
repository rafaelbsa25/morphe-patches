/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches;

import app.morphe.extension.youtube.settings.Settings;

/**
 * Local Audio Output: plays the audio of a video cast without ads on this device too.
 * The player is {@link app.morphe.extension.youtube.cast.LocalAudioOutput}.
 */
public final class LocalAudioOutputPatch {

    private LocalAudioOutputPatch() {
    }

    @SuppressWarnings("SameReturnValue")
    public static boolean isPatchIncluded() {
        return false; // Modified during patching.
    }

    /**
     * Read on each check, so turning the setting on or off applies during a cast,
     * without restarting the app.
     */
    public static boolean isEnabled() {
        return isPatchIncluded() && Settings.LOCAL_AUDIO_OUTPUT.get();
    }
}
