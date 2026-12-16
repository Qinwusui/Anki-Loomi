package com.anki.loomi.home

import com.anki.loomi.model.BaseMviViewModel
import com.anki.loomi.model.RequestFailure
import com.anki.loomi.network.Api
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.maplibre.android.module.http.HttpRequestUtil

private const val HOST = "basemaps.cartocdn.com"
private val tilePath = Regex("/rastertiles/(light_all|dark_all)/[0-9]+/[0-9]+/[0-9]+[.]png")

/** 使用 CARTO 官方栅格路径，隔离旧的无密钥缓存。样式和 MapLibre 的缓存键不含凭据。 */
internal fun cartoStyle(dark: Boolean): String {
    val layer = if (dark) "dark_all" else "light_all"
    return """{"version":8,"sources":{"carto":{"type":"raster","tiles":["https://$HOST/rastertiles/$layer/{z}/{x}/{y}.png"],"tileSize":256,"maxzoom":18,"attribution":"© OpenStreetMap contributors, © CARTO"}},"layers":[{"id":"base","type":"raster","source":"carto"}]}"""
}

/** 只在最终发送至白名单 HTTPS 主机时加入凭据，拒绝其他路径、端口和重定向。 */
internal fun tileRequest(original: Request, key: String?): Request {
    val url = original.url
    if (original.method != "GET" || !url.isHttps || url.host != HOST || url.port != 443 ||
        !tilePath.matches(url.encodedPath) || key.isNullOrBlank()
    ) throw IOException("地图请求不可用")
    val signed = url.newBuilder().setQueryParameter("key", key).build()
    return original.newBuilder().url(signed).build()
}

/** 全局 MapLibre 客户端只持有可清空的凭据容器，不引用页面、会话或 ViewModel。 */
private class CartoTransport : Interceptor {
    val credential = AtomicReference<String?>()
    val denied = MutableStateFlow(false)
    val client = OkHttpClient.Builder()
        .followRedirects(false).followSslRedirects(false)
        .addInterceptor(this).build()

    override fun intercept(chain: Interceptor.Chain): Response {
        val original = chain.request()
        val key = credential.get()
        val response = chain.proceed(tileRequest(original, key))
        if (response.code in setOf(401, 403, 429) && credential.get() == key) denied.value = true
        return response.newBuilder().request(original).build()
    }

    fun clear() {
        credential.set(null)
        client.dispatcher.cancelAll()
        denied.value = false
    }
}

internal enum class BasemapState { Loading, Ready, Missing, Failed }
internal enum class BasemapIntent { Retry }

/** 地图首次进入时才获取配置。登录会话改变即清理，刷新令牌不触发重复获取。 */
internal class BasemapViewModel(private val api: Api) :
    BaseMviViewModel<BasemapState, BasemapIntent, Unit>(BasemapState.Loading) {
    private val retry = MutableStateFlow(0)
    private val tiles = CartoTransport()

    init {
        launch {
            tiles.denied.collect { denied -> if (denied) reduce { BasemapState.Failed } }
        }
        launch {
            val session = api.sessions.map { it?.sessionId }.distinctUntilChanged()
            combine(session, retry) { id, attempt -> id to attempt }.collectLatest { (id, _) ->
                tiles.clear()
                reduce { BasemapState.Loading }
                if (id.isNullOrBlank()) return@collectLatest
                try {
                    val key = api.basemapKey().trim()
                    if (key.isEmpty()) {
                        reduce { BasemapState.Missing }
                        return@collectLatest
                    }
                    tiles.credential.set(key)
                    HttpRequestUtil.setPrintRequestUrlOnFailure(false)
                    HttpRequestUtil.setLogEnabled(false)
                    HttpRequestUtil.setOkHttpClient(tiles.client)
                    reduce { BasemapState.Ready }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: RequestFailure) {
                    reduce { if (e.status == 503) BasemapState.Missing else BasemapState.Failed }
                } catch (_: IOException) {
                    reduce { BasemapState.Failed }
                } catch (_: IllegalArgumentException) {
                    reduce { BasemapState.Failed }
                }
            }
        }
    }

    override fun accept(intent: BasemapIntent): Unit = when (intent) {
        BasemapIntent.Retry -> retry.update { it + 1 }
    }

    override fun onCleared() {
        tiles.clear()
        super.onCleared()
    }
}
