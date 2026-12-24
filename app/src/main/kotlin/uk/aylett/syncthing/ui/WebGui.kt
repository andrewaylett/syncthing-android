/*
 * Copyright 2026 Andrew Aylett
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package uk.aylett.syncthing.ui

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uk.aylett.syncthing.engine.SyncthingApi
import java.io.IOException

/** Syncthing's web GUI, already logged in. */
@Composable
fun WebGui(
  api: SyncthingApi,
  password: String,
  modifier: Modifier = Modifier,
) {
  // Syncthing makes a new one of these when it restarts, and the page has to start again too.
  key(api) {
    val isReady by produceState(false) {
      logIn(api, password)
      value = true
    }
    Box(modifier, contentAlignment = Alignment.Center) {
      if (isReady) {
        AndroidView(
          factory = { context -> webView(context).apply { loadUrl(api.address) } },
          modifier = Modifier.matchParentSize(),
          onRelease = WebView::destroy,
        )
      } else {
        CircularProgressIndicator()
      }
    }
  }
}

private suspend fun logIn(
  api: SyncthingApi,
  password: String,
) {
  val cookies =
    try {
      withContext(Dispatchers.IO) { api.logIn(password) }
    } catch (e: IOException) {
      // The user has changed the password, so the page will ask for it.
      emptyList()
    }
  cookies.forEach { CookieManager.getInstance().setCookie(api.address, it) }
}

// The page is Syncthing's own, and does nothing without scripts.
@SuppressLint("SetJavaScriptEnabled")
private fun webView(context: Context) =
  WebView(context).apply {
    settings.javaScriptEnabled = true
    settings.domStorageEnabled = true
    // Without one of these, the page cannot ask for confirmation.
    webChromeClient = WebChromeClient()
    webViewClient = LocalPagesOnly
  }

/** Sends links to other sites, such as Syncthing's documentation, to the user's browser. */
private object LocalPagesOnly : WebViewClient() {
  override fun shouldOverrideUrlLoading(
    view: WebView,
    request: WebResourceRequest,
  ): Boolean {
    if (request.url.host == "127.0.0.1") return false
    try {
      view.context.startActivity(Intent(Intent.ACTION_VIEW, request.url))
    } catch (e: ActivityNotFoundException) {
      // There is no browser. Not leaving the page is the best that can be done.
    }
    return true
  }
}
