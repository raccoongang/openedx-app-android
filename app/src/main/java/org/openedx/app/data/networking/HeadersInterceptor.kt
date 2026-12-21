package org.openedx.app.data.networking

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import org.openedx.core.config.Config
import org.openedx.core.data.storage.CorePreferences
import org.openedx.core.instance.Instance
import org.openedx.core.instance.InstanceProvider
import org.openedx.core.instance.RequestInstance
import org.openedx.core.presentation.global.AppData

class HeadersInterceptor(
    private val appData: AppData,
    private val config: Config,
    private val preferencesManager: CorePreferences,
    private val instanceProvider: InstanceProvider,
    private val instanceByKey: (String) -> Instance? = { null },
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response = chain.run {
        val request = request()
        proceed(
            request.newBuilder().apply {
                // The token of the site the request belongs to, of that site's type, and only to that site's host.
                val site = siteOf(request)
                val siteConfig = configOf(site)?.takeIf { request.isTo(it) }
                val token = preferencesManager.accessToken(site.instanceKey)
                if (token.isNotEmpty() && request.header(AUTHORIZATION) == null && siteConfig != null) {
                    addHeader(AUTHORIZATION, "${siteConfig.getAccessTokenType()} $token")
                }

                addHeader("Accept", "application/json")

                val httpAgent = System.getProperty("http.agent") ?: ""
                addHeader("User-Agent", "$httpAgent ${appData.appUserAgent}")
            }.build()
        )
    }

    /** Whether [request] goes to the host of the site it belongs to: the one it is tagged with, or the selected one. */
    fun targetsItsSite(request: Request): Boolean = configOf(siteOf(request))?.let { request.isTo(it) } == true

    private fun siteOf(request: Request): RequestInstance =
        request.tag(RequestInstance::class.java) ?: RequestInstance(instanceProvider.currentInstance?.key)

    /**
     * The configuration of [site], whichever site is selected: the app-level one for no instance, none for a site no
     * longer in the catalog.
     */
    private fun configOf(site: RequestInstance): Config? = when (val key = site.instanceKey) {
        null -> config.forInstance(null)
        else -> instanceByKey(key)?.let(config::forInstance)
    }

    /** Whether this request goes to the host of [siteConfig]; a host that does not parse matches nothing. */
    private fun Request.isTo(siteConfig: Config): Boolean =
        siteConfig.getApiHostURL().toHttpUrlOrNull()?.let(url::isSameOrigin) == true

    private companion object {
        const val AUTHORIZATION = "Authorization"
    }
}
