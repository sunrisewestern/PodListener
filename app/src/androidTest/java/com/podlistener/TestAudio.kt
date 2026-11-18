package com.podlistener

import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

object TestAudio {
    /** 8 kHz, 16-bit mono PCM WAV of silence: plays offline in ExoPlayer. */
    fun writeSilentWav(file: File, seconds: Int): File {
        val sampleRate = 8_000
        val dataSize = sampleRate * 2 * seconds
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(36 + dataSize); put("WAVE".toByteArray())
            put("fmt ".toByteArray()); putInt(16); putShort(1); putShort(1)
            putInt(sampleRate); putInt(sampleRate * 2); putShort(2); putShort(16)
            put("data".toByteArray()); putInt(dataSize)
        }
        FileOutputStream(file).use {
            it.write(header.array())
            it.write(ByteArray(dataSize))
        }
        return file
    }
}
