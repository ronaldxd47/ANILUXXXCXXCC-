package com.example.playback.datasource

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.TransferListener
import com.example.data.stream.model.RequestPolicy

/**
 * [DataSource.Factory] yang memilih header dari [RequestPolicy] secara dinamis per request
 * (manifest vs segmen media vs key enkripsi vs subtitle) dengan isolasi credential lintas-origin.
 */
@OptIn(UnstableApi::class)
class PolicyAwareHttpDataSourceFactory(
    private val baseFactory: DefaultHttpDataSource.Factory,
    private val requestPolicy: RequestPolicy,
    private val subtitleUrls: Set<String>
) : DataSource.Factory {

    override fun createDataSource(): DataSource {
        return PolicyAwareHttpDataSource(
            delegate = baseFactory.createDataSource() as DefaultHttpDataSource,
            requestPolicy = requestPolicy,
            subtitleUrls = subtitleUrls
        )
    }
}

@OptIn(UnstableApi::class)
private class PolicyAwareHttpDataSource(
    private val delegate: DefaultHttpDataSource,
    private val requestPolicy: RequestPolicy,
    private val subtitleUrls: Set<String>
) : DataSource {

    override fun addTransferListener(transferListener: TransferListener) {
        delegate.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        val url = dataSpec.uri.toString()
        val lower = url.lowercase()
        val isSubtitle = subtitleUrls.contains(url) ||
            lower.contains(".vtt") || lower.contains(".srt") ||
            lower.contains(".ass") || lower.contains(".ssa")
        val isManifest = lower.contains(".m3u8") || lower.contains(".mpd")
        val isKey = !isSubtitle && !isManifest &&
            (lower.endsWith(".key") || lower.contains(".key?") || lower.contains("/key"))

        delegate.clearAllRequestProperties()
        requestPolicy.headersForRequest(
            targetUrl = url,
            isSubtitle = isSubtitle,
            isKey = isKey,
            isManifest = isManifest
        ).forEach { (key, value) ->
            if (!key.equals("User-Agent", ignoreCase = true) &&
                !key.equals("Host", ignoreCase = true) &&
                !key.equals("Content-Length", ignoreCase = true)
            ) {
                delegate.setRequestProperty(key, value)
            }
        }
        return delegate.open(dataSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        delegate.read(buffer, offset, length)

    override fun getUri(): Uri? = delegate.uri

    override fun getResponseHeaders(): Map<String, List<String>> = delegate.responseHeaders

    override fun close() {
        delegate.close()
    }
}
