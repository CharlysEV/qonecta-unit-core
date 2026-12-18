package com.andrerinas.openheadunit.aap

import com.andrerinas.openheadunit.utils.Settings

/**
 * Which projection may look for a phone on its own.
 *
 * Only the favourite chosen on the home screen does: ★ Android Auto or ★ CarPlay. With
 * "Last" or "Car" as favourite, the protocol used last stands in for it, so drivers who never
 * pinned one keep connecting automatically to what they use. Tapping Connect always works for
 * both; this only decides what starts by itself.
 *
 * Why: an iPhone-only car (#95) still brought up the Android Auto Wi-Fi Direct group at every
 * start, and that group could stay stuck in the car's Wi-Fi stack and block CarPlay.
 */
object AutoSearchPolicy {
    const val ANDROID_AUTO = "aa"
    const val CARPLAY = "carplay"

    fun autoTarget(startupScreen: String, lastHomeProtocol: String): String =
        Settings.resolveInitialHomeProtocol(startupScreen, lastHomeProtocol)

    fun mayAutoStartAndroidAuto(startupScreen: String, lastHomeProtocol: String): Boolean =
        autoTarget(startupScreen, lastHomeProtocol) == ANDROID_AUTO

    fun mayAutoStartCarPlay(startupScreen: String, lastHomeProtocol: String): Boolean =
        autoTarget(startupScreen, lastHomeProtocol) == CARPLAY

    fun mayAutoStartAndroidAuto(settings: Settings): Boolean =
        mayAutoStartAndroidAuto(settings.homeStartupScreen, settings.lastHomeProtocol)

    fun mayAutoStartCarPlay(settings: Settings): Boolean =
        mayAutoStartCarPlay(settings.homeStartupScreen, settings.lastHomeProtocol)
}
