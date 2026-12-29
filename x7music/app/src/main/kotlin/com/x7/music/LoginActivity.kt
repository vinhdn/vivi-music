package com.x7.music

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import com.x7.music.ui.Palette
import com.x7.music.ui.Units
import com.x7.music.ui.button
import com.x7.music.ui.pill
import com.x7.music.ui.text
import org.json.JSONArray

/** Google's own sign-in page, in a process of its own. Hands back what the browser holds once YouTube Music has opened. */
class LoginActivity : Activity() {
    private lateinit var web: WebView
    private lateinit var use: android.view.View

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handler.removeCallbacks(end)
        val metrics = resources.displayMetrics
        val u = Units(minOf(metrics.heightPixels / 720f, metrics.widthPixels / 760f))
        web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String?) {
                    val ready = url?.startsWith(MUSIC) == true && "SAPISID" in CookieManager.getInstance().getCookie(MUSIC).orEmpty()
                    use.visibility = if (ready) android.view.View.VISIBLE else android.view.View.GONE
                }
            }
        }
        use = pill(u, R.string.use_account, accent = true, onClick = ::handBack).apply { visibility = android.view.View.GONE }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Palette.BACKGROUND)
            addView(LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(u(12), 0, u(16), 0)
                addView(button(u, R.drawable.ic_back, R.string.back, 20) { finish() }, u(72), u(72))
                addView(text(u, 24, bold = true).apply { setText(R.string.sign_in_google) },
                    LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = u(12) })
                addView(use, WRAP_CONTENT, u(64))
            }, MATCH_PARENT, u(88))
            addView(web, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        })
        // Always a fresh sign-in: the account that was here before may not be the one wanted now.
        CookieManager.getInstance().removeAllCookies { web.loadUrl("https://accounts.google.com/ServiceLogin?continue=https%3A%2F%2Fmusic.youtube.com") }
    }

    private fun handBack() {
        use.isEnabled = false
        web.evaluateJavascript(
            "(function(){var c=(window.ytcfg&&window.ytcfg.data_)||(window.yt&&window.yt.config_)||{};" +
                "return [c.DELEGATED_SESSION_ID||c.DATASYNC_ID||'',c.VISITOR_DATA||''];})()"
        ) { found ->
            val values = runCatching { JSONArray(found) }.getOrNull()
            setResult(RESULT_OK, Intent()
                .putExtra(COOKIE, CookieManager.getInstance().getCookie(MUSIC))
                .putExtra(DATA_SYNC_ID, values?.optString(0))
                .putExtra(VISITOR_DATA, values?.optString(1)))
            finish()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() = if (web.canGoBack()) web.goBack() else finish()

    override fun onDestroy() {
        CookieManager.getInstance().removeAllCookies(null)
        web.destroy()
        super.onDestroy()
        if (isFinishing) handler.postDelayed(end, 1_000)
    }

    companion object {
        private val handler = Handler(Looper.getMainLooper())

        /** Android would keep the empty process, and the 180 MB that the browser took. */
        private val end = Runnable { Process.killProcess(Process.myPid()) }

        const val COOKIE = "cookie"
        const val DATA_SYNC_ID = "data_sync_id"
        const val VISITOR_DATA = "visitor_data"
        private const val MUSIC = "https://music.youtube.com"
    }
}
