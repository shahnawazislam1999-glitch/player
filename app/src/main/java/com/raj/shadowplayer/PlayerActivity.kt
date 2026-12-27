package com.raj.shadowplayer

import android.Manifest
import android.app.PictureInPictureParams
import android.content.res.Configuration
import android.util.Rational
import androidx.lifecycle.Lifecycle
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import android.annotation.SuppressLint
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.WindowManager
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

/** The full screen player. Opens in landscape (or portrait if you chose that last time) with every control hidden. */
class PlayerActivity : AppCompatActivity() {
    private lateinit var ui: PlayerUi
    private var pendingKind = "main"
    private var leavingForPicker = false     // a file picker / settings screen is opening: pause as usual instead of playing on

    private var openNotifSettingsIfDenied = false
    private val askNotif = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        // asked from the floating-window screen and refused for good: send the learner to the app's notification settings
        if (!granted && openNotifSettingsIfDenied) openNotificationSettings()
        openNotifSettingsIfDenied = false
    }

    private val subsPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) ui.onSubsPicked(pendingKind, uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        alive++
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= 28) {
            val lp = window.attributes
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            window.attributes = lp
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)
        ui = PlayerUi(this)
        FloatBridge.attach(ui)
        ui.requestVideo = { delta -> openRelative(delta) }
        requestedOrientation = ui.fsOrientation()
        setContentView(ui.panel)
        hideBars()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // back = shrink the video into the floating window; its X button closes it
                if (!ui.handleBack() && !enterFloating()) finish()
            }
        })

        val item = resolveItem(intent)
        if (item == null) {
            finish()
            return
        }
        ui.open(item)
        ui.onFloatingChanged = { updateFloating() }
        updateFloating()
        // smart pen + background play: keep the app alive while minimized
        if (ui.backgroundPlayOn()) PenService.start(this)
        ui.applyFloat()
        val sp = getSharedPreferences("shadowplayer", Context.MODE_PRIVATE)
        if (Build.VERSION.SDK_INT >= 33 && !sp.getBoolean("asked_notif", false) &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            sp.edit().putBoolean("asked_notif", true).apply()
            askNotif.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    // ---- floating video window (Android picture-in-picture)

    private val canFloat: Boolean get() = packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)

    /** Minimizing floats the video, unless a settings screen is opening or the subtitle-only window is switched on. */
    private fun floatOnLeave(): Boolean = canFloat && !leavingForPicker && !(FloatService.wanted(this) && FloatService.canDraw(this))

    private fun floatParams(): PictureInPictureParams {
        // Android accepts shapes between 1:2.39 and 2.39:1 only
        val aspect = ui.videoShape().coerceIn(0.42f, 2.38f)
        val b = PictureInPictureParams.Builder().setAspectRatio(Rational((aspect * 1000).toInt(), 1000))
        if (Build.VERSION.SDK_INT >= 31) b.setAutoEnterEnabled(floatOnLeave()).setSeamlessResizeEnabled(false)
        return b.build()
    }

    fun updateFloating() {
        if (!canFloat) return
        try { setPictureInPictureParams(floatParams()) } catch (e: Exception) { }
    }

    private fun enterFloating(): Boolean {
        if (!canFloat) return false
        return try { enterPictureInPictureMode(floatParams()) } catch (e: Exception) { false }
    }

    /** A screen of the system or another app is about to open from here: do not float for that. */
    fun leaving() {
        leavingForPicker = true
        updateFloating()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT < 31 && floatOnLeave()) enterFloating()     // Android 12+ does this by itself
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        ui.setFloating(isInPictureInPictureMode)
        // the X on the floating window: the screen is already stopped, so close the player
        if (!isInPictureInPictureMode && lifecycle.currentState == Lifecycle.State.CREATED) finish()
    }

    // another video was picked in the library while this one is floating
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val item = resolveItem(intent) ?: return
        if (item.key != ui.openKey()) ui.open(item)
    }

    // the pen's two buttons arrive as PAGE UP / PAGE DOWN: take them first so no on-screen view can swallow them
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val k = event.keyCode
        if (k == KeyEvent.KEYCODE_PAGE_UP || k == KeyEvent.KEYCODE_PAGE_DOWN) {
            if (event.action != KeyEvent.ACTION_DOWN) return true
            if (event.repeatCount > 0 || ui.handlePenKey(k)) return true
        }
        return super.dispatchKeyEvent(event)
    }

    // smart pen / page turner keys while the app is in front (next / previous sentence)
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (event.repeatCount == 0 && ui.handlePenKey(keyCode)) return true
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> return true
        }
        return super.onKeyUp(keyCode, event)
    }

    private fun resolveItem(i: Intent?): VideoItem? {
        val uri = i?.data
        if (i != null && i.action == Intent.ACTION_VIEW && uri != null) {
            // opened from a file manager / another app
            var name = "video"
            var size = 0L
            try {
                contentResolver.query(uri, null, null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (ni >= 0) name = c.getString(ni) ?: name
                        val si = c.getColumnIndex(OpenableColumns.SIZE)
                        if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                    }
                }
            } catch (e: Exception) {
                // keep defaults
            }
            if (name == "video") name = uri.lastPathSegment ?: name
            val path = if (uri.scheme == "file") uri.path else null
            val item = VideoItem("u" + uri.toString().hashCode(), uri, name, 0L, size, "", 0L, path)
            Playlist.items = listOf(item)
            Playlist.index = 0
            return item
        }
        return Playlist.items.getOrNull(Playlist.index)
    }

    /** Previous (-1) / next (+1) video of the list. */
    private fun openRelative(delta: Int): Boolean {
        val n = Playlist.index + delta
        if (n < 0 || n >= Playlist.items.size) return false
        Playlist.index = n
        val item = Playlist.items[n]
        ui.panel.post { ui.open(item) }
        return true
    }

    fun launchSubsPicker(kind: String) {
        pendingKind = kind
        leaving()
        subsPicker.launch(arrayOf("*/*"))     // .srt has no Android MIME type, so never filter
    }

    fun askAllFilesAccess() {
        leaving()
        com.raj.shadowplayer.askAllFilesAccess(this)
    }

    // ---- permissions for the floating subtitle window (opened from the 3-dot menu > Floating subtitle window)

    fun askOverlayPermission() {
        leaving()
        try {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        } catch (e: Exception) {
            leavingForPicker = false
            Toast.makeText(this, "Open Settings > Apps > ShadowPlayer > Display over other apps", Toast.LENGTH_LONG).show()
        }
    }

    fun notificationsAllowed(): Boolean =
        Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    fun askNotificationPermission() {
        if (notificationsAllowed()) return
        openNotifSettingsIfDenied = true
        askNotif.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun openNotificationSettings() {
        leaving()
        try {
            startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
        } catch (e: Exception) {
            leavingForPicker = false
        }
    }

    fun batteryUnrestricted(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    @SuppressLint("BatteryLife")
    fun askBatteryExemption() {
        leaving()
        try {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        } catch (e: Exception) {
            leavingForPicker = false
            try {
                leaving()
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (e2: Exception) {
                leavingForPicker = false
            }
        }
    }

    private fun hideBars() {
        val c = WindowInsetsControllerCompat(window, window.decorView)
        c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        c.hide(WindowInsetsCompat.Type.systemBars())
    }

    // portrait <-> landscape: the activity is not recreated, so re-place the subtitle for the new screen shape
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        ui.panel.post { ui.relayout() }
        hideBars()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideBars()
    }

    override fun onStart() {
        super.onStart()
        FloatBridge.setFront(true)      // the player is on screen: the floating subtitle window steps aside
    }

    override fun onStop() {
        // minimized (not just a picker / settings screen opening): the floating subtitle window may show
        if (!leavingForPicker) FloatBridge.setFront(false)
        // screen switched off (or window closed) while floating
        if (isInPictureInPictureMode && !ui.backgroundPlayOn()) ui.onPause()
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        leavingForPicker = false
        updateFloating()
        hideBars()
        ui.onResume()
        ui.applyFloat()     // e.g. back from the "Display over other apps" settings page
    }

    override fun onPause() {
        // minimized or screen off: keep playing when "Play when minimized" is on; leaving for good (back) or opening a picker pauses
        // the floating window keeps playing
        if (!isInPictureInPictureMode) {
            if (ui.backgroundPlayOn() && !isFinishing && !leavingForPicker) ui.onBackground() else ui.onPause()
        }
        super.onPause()
    }

    override fun onDestroy() {
        FloatBridge.detach(ui)
        ui.release()
        alive--
        if (alive <= 0) {
            alive = 0
            PenService.stop(this)
            FloatService.stop(this)
            FloatBridge.setFront(false)
        }
        super.onDestroy()
    }

    companion object {
        private var alive = 0      // player screens that exist; the background service stops with the last one
    }
}
