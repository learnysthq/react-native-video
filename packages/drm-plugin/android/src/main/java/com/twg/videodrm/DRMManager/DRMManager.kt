package com.twg.videodrm.DRMManager

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem.DrmConfiguration
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.drm.DrmSessionManager
import androidx.media3.exoplayer.drm.FrameworkMediaDrm
import androidx.media3.exoplayer.drm.HttpMediaDrmCallback
import androidx.media3.exoplayer.drm.MediaDrmCallback
import com.twg.video.core.player.DRMManagerSpec
import com.margelo.nitro.NitroModules
import com.margelo.nitro.video.NativeDrmParams
import com.twg.video.core.player.buildHttpDataSourceFactory
import com.twg.video.core.plugins.NativeVideoPlayerSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import java.util.UUID
import android.util.Log
import android.util.Base64

import com.facebook.react.bridge.ReactContext
import com.facebook.react.modules.network.CookieJarContainer
import com.facebook.react.modules.network.ForwardingCookieHandler
import com.margelo.nitro.video.HybridVideoPlayerSourceSpec
import okhttp3.JavaNetCookieJar
import okhttp3.OkHttpClient
import java.io.IOException
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager


class DRMManager(val source: NativeVideoPlayerSource) : DRMManagerSpec {
  override var forceL3: Boolean = false
  private val context: Context
    get() {
      return NitroModules.applicationContext ?: throw Error("Context is not found")
    }

  // An offline licence exists only at the level it was stored at, so L3 cannot open an L1 one.
  // Retrying would only replace the decoder error with "licence file not found".
  override fun canRetryWithL3(drmParams: NativeDrmParams): Boolean =
    drmParams.offlineKeyId.isNullOrEmpty()

  private var headersHash = -1
  private var httpDataSourceFactory: OkHttpDataSource.Factory? = null

  private fun shouldRebuildHttpDataSource(): Boolean {
    val header = source.config.headers
    if (header == null) {
      return false
    }

    val hash = header.hashCode()
    if (hash == headersHash) {
      return false
    }

    headersHash = hash
    return true
  }

  @OptIn(UnstableApi::class)
  private fun getHttpDataSourceFactory(): OkHttpDataSource.Factory {
      if (shouldRebuildHttpDataSource() || httpDataSourceFactory == null) {
          try {
              // ---- Custom ProxySelector: bypass localhost ----
              val proxySelector = object : ProxySelector() {
                  override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {
                      Log.e("LYST DRMManager.kt", "Proxy connection failed: ${ioe?.message}")
                  }

                  override fun select(uri: URI?): List<Proxy> {
                      return if (uri?.host == "localhost" || uri?.host == "127.0.0.1") {
                          listOf(Proxy.NO_PROXY)
                      } else {
                          ProxySelector.getDefault()?.select(uri) ?: listOf(Proxy.NO_PROXY)
                      }
                  }
              }

              // ---- Build custom OkHttpClient with cookie + logging ----
              val isLocalhostHttps = source.uri.startsWith("https://localhost") || source.uri.startsWith("https://127.0.0.1")

              val clientBuilder = OkHttpClient.Builder()
                  .proxySelector(proxySelector)
                  .cookieJar(com.facebook.react.modules.network.ReactCookieJarContainer())

              // Trust self-signed certs for localhost proxy
              if (isLocalhostHttps) {
                  val trustAllManager = object : X509TrustManager {
                      override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                      override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                      override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
                  }
                  val sslContext = SSLContext.getInstance("TLS")
                  sslContext.init(null, arrayOf<TrustManager>(trustAllManager), SecureRandom())
                  clientBuilder
                      .sslSocketFactory(sslContext.socketFactory, trustAllManager)
                      .hostnameVerifier { hostname, _ -> hostname == "localhost" || hostname == "127.0.0.1" }
              }

              val client = clientBuilder.build()

              // ---- Attach React Native cookie jar ----
              val container = client.cookieJar as CookieJarContainer
              val handler = ForwardingCookieHandler(context as ReactContext)
              container.setCookieJar(JavaNetCookieJar(handler))

              // ---- Build OkHttpDataSource.Factory for Media3 ----
              val factory = OkHttpDataSource.Factory(client)
                  .setUserAgent(Util.getUserAgent(context, context.packageName))

              // ---- Apply custom headers from source.config ----
              val headers = source.config.headers
              if (headers != null) {
                  factory.setDefaultRequestProperties(headers)
              }

              httpDataSourceFactory = factory

          } catch (e: Exception) {
              Log.e("LYST DRMManager.kt", "❌ Failed to build DRM HttpDataSourceFactory: ${e.message}")
          }
      }

      return httpDataSourceFactory ?: throw Error("Couldn't build HttpDataSourceFactory")
  }

  private fun setSecurityLevel(mediaDrm: FrameworkMediaDrm, level: String) {
    try {
      mediaDrm.setPropertyString("securityLevel", level)
    } catch (e: Exception) {
      Log.w(TAG, "Could not set Widevine securityLevel $level", e)
    }
  }

  @OptIn(UnstableApi::class)
  private fun hasOfflineLicense(mediaDrm: FrameworkMediaDrm, keySetId: ByteArray): Boolean {
    var sessionId: ByteArray? = null
    return try {
      sessionId = mediaDrm.openSession()
      mediaDrm.restoreKeys(sessionId, keySetId)
      true
    } catch (e: Exception) {
      Log.w(TAG, "Offline licence is not stored at this Widevine level", e)
      false
    } finally {
      sessionId?.let { mediaDrm.closeSession(it) }
    }
  }

  // Widevine keeps offline licences per security level: open the one the label names.
  // lstdrmv2 from March 2026 up to 3.1.144 labelled licences L3 but stored them at the device default level,
  // so an L3 licence that is not there is looked up at the default level instead.
  @OptIn(UnstableApi::class)
  private fun createMediaDrm(uuid: UUID, label: String?, keySetId: ByteArray?): FrameworkMediaDrm {
    val mediaDrm = FrameworkMediaDrm.newInstance(uuid)
    if (uuid != C.WIDEVINE_UUID) return mediaDrm

    if (keySetId == null) {
      // When L1 secure decoder fails (e.g. MTK SVP crash), retry with L3
      if (forceL3) setSecurityLevel(mediaDrm, "L3")
      return mediaDrm
    }
    if (label == "L1") {
      setSecurityLevel(mediaDrm, "L1")
      return mediaDrm
    }
    setSecurityLevel(mediaDrm, "L3")
    if (hasOfflineLicense(mediaDrm, keySetId)) return mediaDrm
    mediaDrm.release()
    return FrameworkMediaDrm.newInstance(uuid)
  }

  @OptIn(UnstableApi::class)
  override fun buildDrmSessionManager(
    drmParams: NativeDrmParams,
    drmUuid: UUID?,
    retryCount: Int
  ): DrmSessionManager {
    val uuid = drmUuid ?: throw Error("DRM UUID is not set")

    // Native DRM module returns format "L1#<base64(keySetIdBytes)>" or "L3#<...>"
    val offlineKeyId = drmParams.offlineKeyId?.takeIf { it.isNotEmpty() }
    val offlineKeySetId = offlineKeyId
      ?.let { Base64.decode(it.substringAfter("#"), Base64.DEFAULT) }
      ?.takeIf { it.isNotEmpty() }
    val mediaDrm = createMediaDrm(uuid, offlineKeyId?.substringBefore("#", ""), offlineKeySetId)
    val drmCallback = HttpMediaDrmCallback(
      drmParams.licenseUrl,
      getHttpDataSourceFactory(),
    )

    drmParams.licenseHeaders?.forEach { (key, value) ->
      drmCallback.setKeyRequestProperty(key, value)
    }

    val builder = DefaultDrmSessionManager.Builder()
      .setUuidAndExoMediaDrmProvider(uuid) { mediaDrm }
      .setMultiSession(drmParams.multiSession == true)
      // Retry key/provisioning requests up to 3 times — matches old ExoPlayer
      // patch where onKeysError retried provisioning before giving up
      .setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(3))

    val drmSessionManager = builder.build(drmCallback)

    // ✅ handle offline keyset (same as old ExoPlayer)
    if (offlineKeySetId != null) {
      drmSessionManager.setMode(DefaultDrmSessionManager.MODE_QUERY, offlineKeySetId)
    }

    return drmSessionManager
  }

  @OptIn(UnstableApi::class)
  override fun getDRMConfiguration(drmParams: NativeDrmParams): DrmConfiguration {
    val uuid = Util.getDrmUuid(drmParams.type ?: "widevine") ?: throw Error("DRM UUID is not set")

    val configurationBuilder =  DrmConfiguration.Builder(uuid)
      .setMultiSession(drmParams.multiSession == true)
      .setLicenseUri(drmParams.licenseUrl)

    drmParams.licenseHeaders?.let {
      configurationBuilder.setLicenseRequestHeaders(it)
    }

    return configurationBuilder.build()
  }

  private companion object {
    const val TAG = "LYST DRMManager.kt"
  }
}
