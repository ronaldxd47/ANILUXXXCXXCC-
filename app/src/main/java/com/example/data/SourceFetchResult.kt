package com.example.data

import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/**
 * Representasi hasil bertipe (typed result) untuk pengambilan data per sumber
 * agar UI & repository membedakan sukses, kosong, timeout, blokir, dan error jaringan.
 */
sealed class SourceFetchResult<out T> {
    data class Success<T>(val data: T, val itemCount: Int) : SourceFetchResult<T>()
    data class Empty(val reason: String = "Sumber tidak mengembalikan item") : SourceFetchResult<Nothing>()
    data class Timeout(val timeoutMs: Long) : SourceFetchResult<Nothing>()
    data class NetworkError(val reason: String) : SourceFetchResult<Nothing>()
    data class Blocked(val statusCode: Int, val reason: String) : SourceFetchResult<Nothing>()
    data class ParseError(val reason: String) : SourceFetchResult<Nothing>()
    data class UnsupportedResponse(val reason: String) : SourceFetchResult<Nothing>()
    data object Cancelled : SourceFetchResult<Nothing>()

    val isHealthy: Boolean
        get() = this is Success
}

data class SourceHealthSnapshot(
    val source: String,
    val result: SourceFetchResult<Int>,
    val durationMs: Long,
    val checkedAtNano: Long = System.nanoTime()
)

internal fun classifySourceException(error: Throwable): SourceFetchResult<Nothing> {
    val msg = error.message.orEmpty()
    return when {
        error is SocketTimeoutException || msg.contains("timeout", ignoreCase = true) ->
            SourceFetchResult.Timeout(0L)
        msg.contains("403") || msg.contains("429") || msg.contains("cloudflare", ignoreCase = true) -> {
            val code = when {
                msg.contains("429") -> 429
                msg.contains("403") -> 403
                else -> 403
            }
            SourceFetchResult.Blocked(code, msg.ifBlank { "Diblokir oleh upstream" })
        }
        error is UnknownHostException || error is SSLException || error is IOException ->
            SourceFetchResult.NetworkError(msg.ifBlank { error::class.java.simpleName })
        else ->
            SourceFetchResult.ParseError(msg.ifBlank { error::class.java.simpleName })
    }
}
