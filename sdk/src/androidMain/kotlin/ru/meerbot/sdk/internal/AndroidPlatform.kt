package ru.meerbot.sdk.internal

import android.os.Handler
import android.os.Looper
import android.util.Log

internal actual fun platformLog(warn: Boolean, message: String, error: Throwable?) {
    if (warn) Log.w(TAG, message, error) else Log.e(TAG, message, error)
}

internal actual fun platformLogInfo(message: String) {
    Log.i(TAG, message)
}

internal actual fun mainThreadExecutor(): MainThreadSerialExecutor {
    val handler = Handler(Looper.getMainLooper())
    return MainThreadSerialExecutor(
        isMainThread = { Looper.myLooper() == Looper.getMainLooper() },
        postToMain = { handler.post(it) },
    )
}

private const val TAG = "MeerBot"
