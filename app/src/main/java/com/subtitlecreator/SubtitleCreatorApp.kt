package com.subtitlecreator

import android.app.Application
import android.content.ComponentCallbacks2
import android.util.Log
import com.subtitlecreator.jni.WhisperLib
import com.subtitlecreator.service.PipelineStore
import com.subtitlecreator.service.WhisperService

class SubtitleCreatorApp : Application() {
    override fun onCreate() {
        super.onCreate()
        PipelineStore.ensureInitialized(this)
        try {
            Log.i(TAG, "whisper.cpp info: ${WhisperLib.systemInfo()}")
        } catch (t: Throwable) {
            Log.w(TAG, "Could not load whisper_jni yet: ${t.message}")
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) {
            WhisperService.getInstance(this).releaseIfIdle()
        }
    }

    companion object { private const val TAG = "App" }
}
