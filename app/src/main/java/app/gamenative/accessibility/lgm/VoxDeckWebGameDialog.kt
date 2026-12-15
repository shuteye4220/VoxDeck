package app.gamenative.accessibility.lgm

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.gamenative.accessibility.speech.VoxDeckSpeechRouter

/**
 * Accessible full-screen WebView host for Stormux Linux Game Manager browser audio games
 * (Aliens, Echo Commander, QuentinC Play Room, Oriol Gomez Minigames, Battle Weary,
 * Cacophony, Trigaea).
 *
 * Android's stock WebView omits window.speechSynthesis, so VoxDeck injects a lightweight
 * JavaScript polyfill backed by VoxDeckSpeechRouter (SandFly / BackTalk / Direct TTS),
 * enables WebAudio playback without gesture blocking, and preserves native ARIA live
 * regions and hardware keyboard focus.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun VoxDeckWebGameDialog(
    gameName: String,
    url: String,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var pageTitle by remember(gameName) { mutableStateOf(gameName) }

    val speechJsBridge = remember {
        object {
            @JavascriptInterface
            fun speak(text: String?, interrupt: Boolean) {
                val clean = text?.trim().orEmpty()
                if (clean.isNotEmpty()) {
                    VoxDeckSpeechRouter.speak(clean, interrupt = interrupt)
                }
            }

            @JavascriptInterface
            fun cancel() {
                VoxDeckSpeechRouter.stop()
            }
        }
    }

    DisposableEffect(Unit) {
        VoxDeckSpeechRouter.init(context)
        VoxDeckSpeechRouter.announce("Opening $gameName")
        onDispose {
            VoxDeckSpeechRouter.stop()
            runCatching {
                webViewRef?.stopLoading()
                webViewRef?.destroy()
            }
        }
    }

    Dialog(
        onDismissRequest = {
            val wv = webViewRef
            if (wv != null && wv.canGoBack()) {
                wv.goBack()
            } else {
                onDismiss()
            }
        },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnClickOutside = false,
        ),
    ) {
        Scaffold(
            topBar = {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = pageTitle,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .weight(1f)
                                .semantics { heading() },
                        )
                        TextButton(
                            onClick = {
                                webViewRef?.reload()
                                VoxDeckSpeechRouter.announce("Reloading $gameName")
                            },
                            modifier = Modifier.semantics {
                                contentDescription = "Reload $gameName"
                            },
                        ) {
                            Text("Reload", modifier = Modifier.clearAndSetSemantics {})
                        }
                        TextButton(
                            onClick = {
                                runCatching {
                                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                                }
                            },
                            modifier = Modifier.semantics {
                                contentDescription = "Open $gameName in external browser"
                            },
                        ) {
                            Text("Browser", modifier = Modifier.clearAndSetSemantics {})
                        }
                        TextButton(
                            onClick = onDismiss,
                            modifier = Modifier.semantics {
                                contentDescription = "Close $gameName"
                            },
                        ) {
                            Text("Close", modifier = Modifier.clearAndSetSemantics {})
                        }
                    }
                    HorizontalDivider()
                }
            },
        ) { paddingValues ->
            AndroidView(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(paddingValues),
                factory = { ctx ->
                    WebView(ctx).apply {
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        )
                        isFocusable = true
                        isFocusableInTouchMode = true
                        settings.apply {
                            javaScriptEnabled = true
                            domStorageEnabled = true
                            mediaPlaybackRequiresUserGesture = false
                            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                            loadWithOverviewMode = true
                            useWideViewPort = true
                        }
                        addJavascriptInterface(speechJsBridge, "EchoDeckWebSpeech")
                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(
                                view: WebView?,
                                request: WebResourceRequest?,
                            ): Boolean = false

                            override fun onPageFinished(view: WebView?, finishedUrl: String?) {
                                super.onPageFinished(view, finishedUrl)
                                view?.evaluateJavascript(WEB_SPEECH_POLYFILL_JS, null)
                            }
                        }
                        webChromeClient = object : WebChromeClient() {
                            override fun onReceivedTitle(view: WebView?, title: String?) {
                                if (!title.isNullOrBlank()) {
                                    pageTitle = title
                                }
                            }
                        }
                        loadUrl(url)
                        requestFocus()
                        webViewRef = this
                    }
                },
                update = { webViewRef = it },
            )
        }
    }
}

private const val WEB_SPEECH_POLYFILL_JS = """
(function() {
  if (window.__voxDeckSpeechPolyfilled) return;
  window.__voxDeckSpeechPolyfilled = true;
  if (!window.SpeechSynthesisUtterance) {
    window.SpeechSynthesisUtterance = function(text) {
      this.text = text || '';
      this.lang = 'en-US';
      this.rate = 1.0;
      this.pitch = 1.0;
      this.volume = 1.0;
      this.onstart = null;
      this.onend = null;
      this.onerror = null;
    };
  }
  var synth = {
    speaking: false,
    pending: false,
    paused: false,
    speak: function(utterance) {
      try {
        var txt = (typeof utterance === 'string') ? utterance : (utterance && utterance.text ? String(utterance.text) : '');
        if (!txt) return;
        this.speaking = true;
        if (utterance && typeof utterance.onstart === 'function') {
          try { utterance.onstart(); } catch (_) {}
        }
        if (window.VoxDeckWebSpeech && window.VoxDeckWebSpeech.speak) {
          window.VoxDeckWebSpeech.speak(txt, false);
        }
        this.speaking = false;
        if (utterance && typeof utterance.onend === 'function') {
          try { utterance.onend(); } catch (_) {}
        }
      } catch (_) {}
    },
    cancel: function() {
      this.speaking = false;
      this.pending = false;
      try {
        if (window.VoxDeckWebSpeech && window.VoxDeckWebSpeech.cancel) {
          window.VoxDeckWebSpeech.cancel();
        }
      } catch (_) {}
    },
    pause: function() { this.paused = true; },
    resume: function() { this.paused = false; },
    getVoices: function() {
      return [{ name: 'VoxDeck Speech', lang: 'en-US', default: true, localService: true, voiceURI: 'voxdeck' }];
    },
    addEventListener: function() {},
    removeEventListener: function() {}
  };
  try {
    Object.defineProperty(window, 'speechSynthesis', { value: synth, configurable: true });
  } catch (_) {
    window.speechSynthesis = synth;
  }
})();
"""
