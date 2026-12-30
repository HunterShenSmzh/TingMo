package cn.tingmo.app

import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient

// Zero preserves the provider's own read and call limits.
internal const val MAX_MODEL_TIMEOUT_SECONDS = 3600

internal fun OkHttpClient.withModelTimeout(seconds: Int): OkHttpClient {
    if (seconds !in 1..MAX_MODEL_TIMEOUT_SECONDS) return this
    // Share the connection pool, dispatcher and endpoint restrictions. A slow model
    // needs time to produce the first byte as well as to finish the entire response.
    val limit = seconds.toLong()
    return newBuilder()
        .readTimeout(limit, TimeUnit.SECONDS)
        .writeTimeout(limit, TimeUnit.SECONDS)
        .callTimeout(limit, TimeUnit.SECONDS)
        .build()
}
