package com.astrovno.driveguard.core

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import com.astrovno.driveguard.R

object CameraAlertSound {
    fun play(context: Context) = playResource(context, R.raw.camera_approach)

    fun playAt100Meters(context: Context) = playResource(context, R.raw.camera_100m)

    fun playAtFlash(context: Context) = playResource(context, R.raw.camera_flash)

    private fun playResource(context: Context, soundResource: Int) {
        val player = MediaPlayer()
        try {
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            context.resources.openRawResourceFd(soundResource).use { sound ->
                player.setDataSource(sound.fileDescriptor, sound.startOffset, sound.length)
            }
            player.setOnCompletionListener { it.release() }
            player.setOnErrorListener { failed, _, _ -> failed.release(); true }
            player.prepare()
            player.start()
        } catch (_: Exception) {
            player.release()
        }
    }
}
