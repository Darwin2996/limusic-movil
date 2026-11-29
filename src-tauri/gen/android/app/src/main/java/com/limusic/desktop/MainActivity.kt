package com.limusic.desktop

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

class MainActivity : TauriActivity() {
  private var contentWebView: WebView? = null

  override fun onCreate(savedInstanceState: Bundle?) {
    enableEdgeToEdge()
    super.onCreate(savedInstanceState)
    // Phones stay in portrait (the manifest says so): a phone in landscape is wider than the web
    // layout's tablet breakpoint and would get the desktop UI. Declared there rather than asked for
    // here, because on HyperOS asking at runtime turns the phone's rotation lock off system-wide.
    // Tablets rotate: they let go of it, which is the one case that asks.
    if (resources.configuration.smallestScreenWidthDp >= 600) {
      requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    }
  }

  /** The volume booster: volume up with the phone already at its maximum turns the song up past it,
   * to 200%, and volume down brings it back to 100% before the phone's own volume moves. Only while
   * a song plays, and only with the app open: the keys reach no app in the background. */
  override fun dispatchKeyEvent(event: KeyEvent): Boolean {
    val up = event.keyCode == KeyEvent.KEYCODE_VOLUME_UP
    val down = event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
    if ((up || down) && PlaybackService.isPlaying()) {
      val audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
      val atMax = audio.getStreamVolume(AudioManager.STREAM_MUSIC) >= audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
      if ((up && atMax) || (down && PlaybackService.boostPercent > 100)) {
        // One step per press: holding the key would otherwise race to 200% in half a second.
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
          showBoost(PlaybackService.stepBoost(if (up) BOOST_STEP else -BOOST_STEP))
        }
        return true
      }
    }
    return super.dispatchKeyEvent(event)
  }

  // The booster's own volume indicator. The system's panel doesn't move past the maximum, and a
  // toast is easy to miss (HyperOS hides them from apps without notification permission).
  private var boostPanel: LinearLayout? = null
  private lateinit var boostLabel: TextView
  private lateinit var boostBar: ProgressBar
  private val hideBoost = Runnable {
    boostPanel?.animate()?.alpha(0f)?.setDuration(250)?.withEndAction { boostPanel?.visibility = View.GONE }
  }

  private fun showBoost(percent: Int) {
    val panel = boostPanel ?: buildBoostPanel().also { boostPanel = it }
    boostLabel.text = getString(R.string.volume_boost, percent)
    boostBar.progress = percent - 100
    panel.animate().cancel()
    panel.alpha = 1f
    panel.visibility = View.VISIBLE
    panel.removeCallbacks(hideBoost)
    panel.postDelayed(hideBoost, 1_500)
  }

  private fun buildBoostPanel(): LinearLayout {
    val dp = resources.displayMetrics.density
    boostLabel = TextView(this).apply {
      setTextColor(Color.WHITE)
      textSize = 15f
      typeface = Typeface.DEFAULT_BOLD
    }
    boostBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
      max = 100
      progressTintList = ColorStateList.valueOf(Color.rgb(0x8B, 0x5C, 0xF6))
      progressBackgroundTintList = ColorStateList.valueOf(Color.argb(0x55, 0xFF, 0xFF, 0xFF))
    }
    val panel = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      setPadding((18 * dp).toInt(), (12 * dp).toInt(), (18 * dp).toInt(), (10 * dp).toInt())
      background = GradientDrawable().apply {
        cornerRadius = 20 * dp
        setColor(Color.argb(0xEE, 0x1C, 0x1C, 0x22))
      }
      elevation = 8 * dp
      visibility = View.GONE
      addView(boostLabel)
      addView(boostBar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (8 * dp).toInt()).apply {
        topMargin = (8 * dp).toInt()
      })
    }
    val top = ViewCompat.getRootWindowInsets(window.decorView)?.getInsets(WindowInsetsCompat.Type.statusBars())?.top ?: 0
    findViewById<FrameLayout>(android.R.id.content).addView(
      panel,
      FrameLayout.LayoutParams((220 * dp).toInt(), FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
        .apply { topMargin = top + (16 * dp).toInt() },
    )
    return panel
  }

  // A link shared to the app, at launch or while it runs (singleTask: the same activity).
  override fun onStart() {
    super.onStart()
    SharedLinks.capture(intent)
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    setIntent(intent)
    SharedLinks.capture(intent)
  }

  override fun onWebViewCreate(webView: WebView) {
    super.onWebViewCreate(webView)
    contentWebView = webView
    // Rebuild the surface after the first committed visual state too. Android 16 on this device
    // can leave the first WebView frame blank until another view is attached or invalidated.
    webView.postVisualStateCallback(1L, object : WebView.VisualStateCallback() {
      override fun onComplete(requestId: Long) {
        recoverWebViewSurface()
      }
    })
  }

  override fun onWindowFocusChanged(hasFocus: Boolean) {
    super.onWindowFocusChanged(hasFocus)
    if (hasFocus) refreshWebViewSurface()
  }

  /** Request one hardware-backed redraw after the activity regains focus. */
  fun refreshWebViewSurface() {
    contentWebView?.post {
      val webView = contentWebView ?: return@post
      webView.invalidate()
      webView.postInvalidateOnAnimation()
      (webView.parent as? View)?.invalidate()
      window.decorView.postInvalidateOnAnimation()
    }
  }

  /** Reattach the existing WebView to rebuild its hardware surface without reloading the page. */
  fun recoverWebViewSurface() {
    contentWebView?.post {
      val webView = contentWebView ?: return@post
      val parent = webView.parent as? ViewGroup
      if (parent != null) {
        val index = parent.indexOfChild(webView)
        val params = webView.layoutParams
        if (index >= 0 && params != null) {
          parent.removeViewAt(index)
          parent.addView(webView, index, params)
        }
      }
      webView.invalidate()
      webView.postInvalidateOnAnimation()
      parent?.invalidate()
      window.decorView.postInvalidateOnAnimation()
    }
  }

  private companion object {
    const val BOOST_STEP = 10
  }
}
