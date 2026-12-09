/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.patches.youtube.interaction.localaudio

import app.morphe.patcher.patch.patch
import app.morphe.patches.shared.misc.settings.preference.SwitchPreference
import app.morphe.patches.youtube.interaction.cast.castingPatch
import app.morphe.patches.youtube.misc.extension.sharedExtensionPatch
import app.morphe.patches.youtube.misc.playservice.is_21_23_or_greater
import app.morphe.patches.youtube.misc.playservice.versionCheckPatch
import app.morphe.patches.youtube.misc.settings.PreferenceScreen
import app.morphe.patches.youtube.misc.settings.settingsPatch
import app.morphe.patches.youtube.shared.Constants.COMPATIBILITY_YOUTUBE
import app.morphe.util.setExtensionIsPatchIncluded
import java.util.logging.Logger

private const val EXTENSION_CLASS = "Lapp/morphe/extension/youtube/patches/LocalAudioOutputPatch;"

@Suppress("unused")
val localAudioOutputPatch = patch(
    name = "Local audio output",
    description = "Adds an option to keep playing the audio of a video on this device while it is cast " +
            "without ads to another screen. Requires YouTube 21.23 or newer.",
    default = false,
) {
    dependsOn(
        sharedExtensionPatch,
        settingsPatch,
        versionCheckPatch,
        castingPatch,
    )

    compatibleWith(COMPATIBILITY_YOUTUBE)

    execute {
        if (!is_21_23_or_greater) {
            Logger.getLogger(this::class.java.name).warning(
                "Local audio output requires casting without ads, which requires YouTube 21.23 or newer"
            )
            return@execute
        }

        PreferenceScreen.PLAYER.addPreferences(
            SwitchPreference("morphe_local_audio_output", summary = true)
        )

        setExtensionIsPatchIncluded(EXTENSION_CLASS)
    }
}
