package com.rubidiumclient.ui.overlay

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.provider.Settings
import android.os.IBinder
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.rubidiumclient.R
import com.rubidiumclient.config.Config
import com.rubidiumclient.config.OverlayPositions
import com.rubidiumclient.config.Pos
import com.rubidiumclient.module.*
import com.rubidiumclient.module.social.FriendManager
import com.rubidiumclient.session.SessionManager
import com.rubidiumclient.utils.DiagLog
import com.rubidiumclient.ui.dashboard.OverlayUiStore
import com.rubidiumclient.ui.dashboard.OverlayUiStyle
import com.rubidiumclient.ui.theme.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

class OverlayService : Service(), LifecycleOwner, SavedStateRegistryOwner {

    companion object {
        private const val CHANNEL_ID = "ox_overlay"
        private const val NOTIF_ID   = 1002
        private const val ACTION_STOP_OVERLAY = "com.rubidiumclient.STOP_OVERLAY"
        private const val TAG        = "EClientOverlay"

        fun start(ctx: Context) {
            val i = Intent(ctx, OverlayService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i)
            else ctx.startService(i)
        }

        fun stop(ctx: Context) = ctx.stopService(Intent(ctx, OverlayService::class.java))
    }

    private val lcReg   = LifecycleRegistry(this)
    override val lifecycle: Lifecycle get() = lcReg

    private val ssrCtrl = SavedStateRegistryController.create(this)
    override val savedStateRegistry: SavedStateRegistry get() = ssrCtrl.savedStateRegistry

    // Re-created by ensureAlive(): stopSelf() is asynchronous, so a quick
    // disconnect -> connect can deliver onStartCommand to this same instance
    // after tearDown() has already cancelled the scope. Without the reset the
    // service would come back with a dead poller and no volume toggle.
    private var serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private lateinit var wm: android.view.WindowManager
    private var isAttached = false

    private var menuView : ComposeView? = null
    private var fabView  : ComposeView? = null
    private val shortcutViews = mutableMapOf<String, ComposeView>()

    private var volumeToggleJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        ssrCtrl.performRestore(null)
        lcReg.currentState = Lifecycle.State.CREATED
        wm = getSystemService(WINDOW_SERVICE) as android.view.WindowManager
        createChannel()
        OverlayPositions.onChanged = { serviceScope.launch { applyPositionsToViews() } }
        volumeToggleJob?.cancel()
        volumeToggleJob = serviceScope.launch {
            VolumeToggleBus.events.collect { toggleMenu() }
        }
    }

    private var blockedLogged = false
    private var retries = 0
    private var tornDown = false
    private val RETRY_LOG_AT = 4

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_OVERLAY) {
            DiagLog.log(TAG, "stop requested from the notification")
            tearDown()
            stopSelf()
            return START_NOT_STICKY
        }

        ensureAlive()

        startForeground(NOTIF_ID, buildNotif(if (mayDrawOverlays()) "HUD aktif" else "Overlay blocked — allow \"Display over other apps\"", ongoing = true))
        showOverlay()
        lcReg.currentState = Lifecycle.State.RESUMED
        OverlayState.setOverlayVisible(true)
        startStatsPoller()
        // NOT sticky: the service must only ever run because the user asked for
        // it. With START_STICKY the system re-created the service (and re-added
        // the overlay) after the process was killed or the task was swiped
        // away, so the GUI kept reappearing with no way to dismiss it.
        return START_NOT_STICKY
    }

    /**
     * Swiping the app out of Recents destroys the task but, by default, leaves
     * a started Service running — its window overlays keep floating over
     * whatever is on screen with no UI left to turn them off. Tear down
     * explicitly: remove every overlay window, drop the foreground state and
     * notification, then stop.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        DiagLog.log(TAG, "task removed — shutting the overlay down")
        tearDown()
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    /** Re-arms a service instance that was torn down but is still alive. */
    private fun ensureAlive() {
        if (!tornDown) return
        DiagLog.log(TAG, "re-starting after a teardown on the same instance")
        tornDown = false
        if (serviceScope.coroutineContext[Job]?.isActive != true) {
            serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        }
        lcReg.currentState = Lifecycle.State.CREATED
    }

    /**
     * Single teardown path for both onTaskRemoved() and onDestroy(), so the
     * two can never leave different halves of the service alive.
     */
    private fun tearDown() {
        if (tornDown) return
        tornDown = true

        lcReg.currentState = Lifecycle.State.DESTROYED
        OverlayPositions.onChanged = null
        OverlayState.setOverlayVisible(false)
        OverlayState.setMenuOpen(false)

        volumeToggleJob?.cancel()
        // The stats poller would otherwise keep running on a supervisor scope
        // that is never cancelled, holding the service (and its Windows) alive.
        serviceScope.cancel()

        removeAllOverlays()

        runCatching { stopForegroundCompat() }
        runCatching { NotificationManagerCompat.from(this).cancel(NOTIF_ID) }
    }

    // minSdk is 26, so Service.STOP_FOREGROUND_REMOVE (API 24) is always available.
    private fun stopForegroundCompat() {
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    override fun onDestroy() {
        tearDown()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startStatsPoller() {
        serviceScope.launch {
            while (true) {
                // Self-heal: the first attach can fail because the permission
                // was granted after the service started, because the process was
                // recreated, or because a window was removed by the system.
                // Nothing else calls showOverlay() again, so without this the
                // overlay stayed missing for the rest of the session.
                if (!isAttached) {
                    // Throttled: an addView that keeps failing must not spin a
                    // view-creation loop 2x/second. Every 6th pass = ~3 s.
                    if (retries % 6 == 0) showOverlay()
                    if (!isAttached) retries++
                    if (retries == RETRY_LOG_AT) {
                        android.util.Log.w(TAG, "overlay still not attached after $retries attempts" +
                            if (!mayDrawOverlays()) " (permission not granted)" else " (addView keeps failing — see the logged exception)")
                    }
                } else if (retries != 0) {
                    retries = 0
                    blockedLogged = false
                }

                OverlayState.updateActiveModuleCount(ModuleManager.enabledCount())

                delay(500L)
            }
        }
    }

    // FIX (overlayı sağlamlaştırma): removeViewImmediate bir sebeple exception
    // atarsa (view zaten attach değil, servis kısa süreliğine recreate oldu,
    // vb.) sessizce yutup "kaldırıldı" varsaymak hayalet pencere bırakıyordu
    // (bkz. hideMenu()'daki asıl bug). Bütün view kaldırma noktaları artık bu
    // tek merkezi, toleranslı yardımcıdan geçiyor: önce removeViewImmediate,
    // o başarısız olursa removeView ile tekrar dener, GERÇEKTEN kaldırılıp
    // kaldırılmadığını (true/false) döner — çağıran taraf sadece başarılıysa
    // kendi takip state'ini (map/referans) temizlemeli, aksi halde bir
    // sonraki refresh aynı view'in üstüne ikinci bir tane daha ekler.
    private fun safeRemoveView(view: android.view.View?): Boolean {
        if (view == null) return false
        return try {
            wm.removeViewImmediate(view)
            true
        } catch (_: Exception) {
            try {
                wm.removeView(view)
                true
            } catch (_: Exception) {
                false
            }
        }
    }

    private fun overlayParams(
        w: Int, h: Int, x: Float = 0f, y: Float = 0f,
        focusable: Boolean = false, touchable: Boolean = true
    ): android.view.WindowManager.LayoutParams {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else @Suppress("DEPRECATION") android.view.WindowManager.LayoutParams.TYPE_PHONE

        var flags = if (focusable)
            android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            android.view.WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        else
            android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            android.view.WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS

        if (!touchable) flags = flags or android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE

        return android.view.WindowManager.LayoutParams(
            w, h, type, flags, PixelFormat.TRANSLUCENT
        ).apply {
            gravity = android.view.Gravity.TOP or android.view.Gravity.START
            this.x  = x.roundToInt()
            this.y  = y.roundToInt()
        }
    }

    /**
     * True when this app may draw over other apps.
     *
     * TYPE_APPLICATION_OVERLAY needs SYSTEM_ALERT_WINDOW. When it is missing,
     * every wm.addView() below throws SecurityException — and those calls used
     * to be wrapped in `catch (_: Exception) {}`, so the overlay was silently
     * absent: a running foreground service, a notification, and no clickgui,
     * with nothing anywhere saying why. Check it up front instead, say so out
     * loud, and retry automatically once the user grants it.
     */
    private fun mayDrawOverlays(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) Settings.canDrawOverlays(this) else true

    private fun onOverlayBlocked() {
        if (blockedLogged) return
        blockedLogged = true
        android.util.Log.w(TAG, "overlay blocked: SYSTEM_ALERT_WINDOW not granted — the FAB and menu cannot be added until \"Display over other apps\" is allowed for $packageName")
        // Make it visible outside logcat too: the notification is the only thing
        // the user sees while the overlay is unavailable.
        runCatching {
            NotificationManagerCompat.from(this).notify(
                NOTIF_ID,
                buildNotif("Overlay blocked — allow \"Display over other apps\"", ongoing = true)
            )
        }
    }

    private fun showOverlay() {
        if (isAttached) return
        if (!mayDrawOverlays()) {
            onOverlayBlocked()
            return   // the retry loop in startStatsPoller() picks it up once granted
        }
        try {
            // The FAB is the only way to open the menu by touch (the volume
            // keys are the other), so it is always created, whatever the
            // selected menu style is.
            val fabParams = overlayParams(
                android.view.WindowManager.LayoutParams.WRAP_CONTENT,
                android.view.WindowManager.LayoutParams.WRAP_CONTENT,
                OverlayPositions.fab.x, OverlayPositions.fab.y
            )
            fabView = composeView {
                MenuFab(
                    onClick = { toggleMenu() },
                    onDrag  = { dx, dy ->
                        val next = Pos(OverlayPositions.fab.x + dx, OverlayPositions.fab.y + dy)
                        OverlayPositions.fab = next
                        fabParams.x = next.x.roundToInt()
                        fabParams.y = next.y.roundToInt()
                        safeUpdate(fabView, fabParams)
                    }
                )
            }
            wm.addView(fabView, fabParams)

            refreshShortcuts()
            isAttached = true
            blockedLogged = false
            retries = 0
            android.util.Log.i(TAG, "overlay attached: FAB + menu are live")
        } catch (e: Exception) {
            // Never silent again: this is the line that would have answered
            // "the clickgui doesn't show up" the first time it was asked.
            android.util.Log.e(TAG, "overlay attach failed (${e.javaClass.simpleName}: ${e.message})" +
                if (!mayDrawOverlays()) " — SYSTEM_ALERT_WINDOW is not granted" else "", e)
            onOverlayBlocked()
        }
    }

    private fun refreshShortcuts() {
        val unlockedShortcutModules = ModuleManager.shortcutModules()
        val active = unlockedShortcutModules.map { it.name }.toSet()
        shortcutViews.entries.filter { it.key !in active }.forEach { (name, view) ->
            if (safeRemoveView(view)) shortcutViews.remove(name)
        }
        unlockedShortcutModules.forEachIndexed { idx, mod ->
            if (mod.name !in shortcutViews) {
                val pos = OverlayPositions.shortcuts.getOrPut(mod.name) { Pos(50f, 420f + idx * 50f) }
                val params = overlayParams(
                    android.view.WindowManager.LayoutParams.WRAP_CONTENT,
                    android.view.WindowManager.LayoutParams.WRAP_CONTENT,
                    pos.x, pos.y
                )
                val view = composeView {
                    ShortcutButton(
                        module   = mod,
                        onDrag   = { dx, dy ->
                            val cur = OverlayPositions.shortcuts[mod.name] ?: Pos(0f, 0f)
                            val next = Pos(cur.x + dx, cur.y + dy)
                            OverlayPositions.shortcuts[mod.name] = next
                            params.x = next.x.roundToInt(); params.y = next.y.roundToInt()
                            safeUpdate(shortcutViews[mod.name], params)
                        },
                        onToggle = { ModuleManager.toggle(mod) }
                    )
                }
                shortcutViews[mod.name] = view
                try { wm.addView(view, params) } catch (_: Exception) {}
            }
        }
    }

    private fun toggleMenu() { if (menuView != null) hideMenu() else showMenu() }

    private fun showMenu() {
        if (menuView != null) return
        val params = overlayParams(
            android.view.WindowManager.LayoutParams.MATCH_PARENT,
            android.view.WindowManager.LayoutParams.MATCH_PARENT,
            focusable = true
        )
        menuView = composeView {
            val moduleVersion by ModuleManager.version.collectAsState()
            val uiStyle = remember { OverlayUiStore.get(this@OverlayService) }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    // The Classic menu is only a narrow side panel
                    // (Alignment.CenterStart) — the rest of the screen must stay
                    // transparent so the game behind it remains visible. The
                    // CS:GO window is centred, same behaviour.
                    .background(Color.Transparent)
                    .pointerInput(Unit) { detectTapGestures { hideMenu() } }
            ) {
                if (uiStyle == OverlayUiStyle.CSGO) {
                    CsgoMenu(
                        onClose           = { hideMenu() },
                        moduleVersion     = moduleVersion,
                        onShortcutChanged = { refreshShortcuts() },
                        modifier          = Modifier.fillMaxSize()
                    )
                } else {
                    HileMenu(
                        onClose               = { hideMenu() },
                        moduleVersion         = moduleVersion,
                        onShortcutChanged     = { refreshShortcuts() },
                        modifier              = Modifier.align(Alignment.CenterStart)
                    )
                }
            }
        }
        try {
            wm.addView(menuView, params)
            OverlayState.setMenuOpen(true)
        } catch (_: Exception) {
            menuView = null
        }
    }

    private fun hideMenu() {
        val view = menuView ?: return
        if (!safeRemoveView(view)) return // kaldıramadık, state'i senkron tutma (çift hayalet pencereyi önle)
        menuView = null
        OverlayState.setMenuOpen(false)
        SettingsPopupHost.close() // menü kapanınca ortada açık kalmış ayar kutusu da kapansın
    }

    private fun removeAllOverlays() {
        hideMenu()
        listOfNotNull(fabView).plus(shortcutViews.values).forEach { v ->
            safeRemoveView(v)
        }
        fabView = null; shortcutViews.clear(); isAttached = false
    }

    private fun safeUpdate(view: ComposeView?, params: android.view.WindowManager.LayoutParams) {
        view?.let { try { wm.updateViewLayout(it, params) } catch (_: Exception) {} }
    }

    /** After Config.load() (while the overlay is already visible), moves every element to its saved position. */
    private fun applyPositionsToViews() {
        fun snap(view: ComposeView?, pos: Pos) {
            view ?: return
            val params = view.layoutParams as? android.view.WindowManager.LayoutParams ?: return
            params.x = pos.x.roundToInt(); params.y = pos.y.roundToInt()
            safeUpdate(view, params)
        }
        snap(fabView, OverlayPositions.fab)
        shortcutViews.forEach { (name, view) -> OverlayPositions.shortcuts[name]?.let { snap(view, it) } }
    }

    /**
     * Every overlay window is a ComposeView, and every one of them is wrapped
     * in the app theme so the pastel-yellow palette and JetBrains Mono apply
     * to the whole ClickGUI (these windows are added by a Service, so they do
     * not inherit an Activity's theme).
     */
    private fun composeView(content: @Composable () -> Unit) =
        ComposeView(this).apply {
            setViewTreeLifecycleOwner(this@OverlayService)
            setViewTreeSavedStateRegistryOwner(this@OverlayService)
            setContent { RubidiumClientTheme { content() } }
        }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "Eclient Overlay", NotificationManager.IMPORTANCE_MIN)
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    private fun buildNotif(text: String = "HUD aktif", ongoing: Boolean = true) =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_rubidium_logo)
            .setContentTitle("Eclient Overlay")
            .setContentText(text)
            .setOngoing(ongoing)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            // Tapping the notification opens the dashboard, which is where the
            // "Overlay Permission Required" banner and the Disconnect button
            // live. Without this, a blocked overlay gave the user a
            // notification and no route to the fix.
            .setContentIntent(openDashboardIntent())
            // An escape hatch that works even if the task is already gone:
            // notification actions are broadcast to the service via its own
            // PendingIntent, so the overlay can always be dismissed.
            .addAction(0, "Stop overlay", stopOverlayIntent())
            .build()

    private fun stopOverlayIntent(): android.app.PendingIntent? = runCatching {
        android.app.PendingIntent.getService(
            this,
            1,
            Intent(this, OverlayService::class.java).setAction(ACTION_STOP_OVERLAY),
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
        )
    }.getOrNull()

    private fun openDashboardIntent(): android.app.PendingIntent? = runCatching {
        android.app.PendingIntent.getActivity(
            this,
            0,
            Intent(this, com.rubidiumclient.ui.dashboard.DashboardActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
        )
    }.getOrNull()
}

object VolumeToggleBus {
    private val _events = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val events: kotlinx.coroutines.flow.SharedFlow<Unit> = _events

    fun emitToggle() { _events.tryEmit(Unit) }
}


// ─────────────────────────────────────────────────────────────────────────
// Floating widgets
// ─────────────────────────────────────────────────────────────────────────

@Composable
private fun MenuFab(onClick: () -> Unit, onDrag: (Float, Float) -> Unit) {
    var totalDrag  by remember { mutableFloatStateOf(0f) }
    var isDragging by remember { mutableStateOf(false) }

    Box(
        modifier = Modifier
            .size(46.dp)
            .clip(CircleShape)
            // The logo is a white glyph, so the disc behind it stays dark; the
            // pastel-yellow ring is what ties it to the rest of the GUI.
            .background(RubidiumOnBackground)
            .border(2.dp, RubidiumAccent, CircleShape)
            .pointerInput(Unit) { detectTapGestures(onTap = { if (!isDragging) onClick() }) }
            .pointerInput(Unit) {
                detectDragGestures(
                    onDragStart = { isDragging = true; totalDrag = 0f },
                    onDragEnd   = { isDragging = false; if (totalDrag < 12f) onClick() },
                    onDrag      = { c, o -> c.consume(); totalDrag += abs(o.x) + abs(o.y); onDrag(o.x, o.y) }
                )
            },
        contentAlignment = Alignment.Center
    ) {
        androidx.compose.foundation.Image(
            painter            = painterResource(id = R.mipmap.ic_rubidium_logo),
            contentDescription = "Eclient",
            modifier           = Modifier
                .size(30.dp)
                .clip(CircleShape)
        )
    }
}


@Composable
private fun ShortcutButton(module: BaseModule, onDrag: (Float, Float) -> Unit, onToggle: () -> Unit) {
    var enabled    by remember { mutableStateOf(module.isEnabled) }
    var totalDrag  by remember { mutableFloatStateOf(0f) }
    var isDragging by remember { mutableStateOf(false) }
    LaunchedEffect(module) { module.enabledFlow.collect { enabled = it } }

    val bgColor = if (enabled) RubidiumModuleActive else RubidiumSurface
    val borderColor = if (enabled) RubidiumModuleActiveBorder else RubidiumOutlineStrong
    val textColor   = if (enabled) RubidiumModuleActiveText else RubidiumOnSurface

    Box(
        modifier = Modifier
            .wrapContentSize()
            .clip(RoundedCornerShape(50.dp))
            .background(bgColor)
            .border(if (enabled) 1.5.dp else 1.dp, borderColor, RoundedCornerShape(50.dp))
            .pointerInput(Unit) { detectTapGestures(onTap = { if (!isDragging) onToggle() }) }
            .pointerInput(Unit) {
                detectDragGestures(
                    onDragStart = { isDragging = true; totalDrag = 0f },
                    onDragEnd   = { isDragging = false; if (totalDrag < 12f) onToggle() },
                    onDrag      = { c, o -> c.consume(); totalDrag += abs(o.x) + abs(o.y); onDrag(o.x, o.y) }
                )
            }
            .padding(horizontal = 16.dp, vertical = 9.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            module.name,
            fontSize = 12.sp,
            fontWeight = if (enabled) FontWeight.SemiBold else FontWeight.Normal,
            color = textColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}


// ─────────────────────────────────────────────────────────────────────────
// Classic menu (side panel)
// ─────────────────────────────────────────────────────────────────────────

private enum class MenuSection(val displayName: String) {
    COMBAT("Combat"), MOVEMENT("Movement"), VISUAL("Visual"), PLAYER("Player"), WORLD("World"), MISC("Misc"),
    FRIENDS("Friends"), CONFIG("Config")
}

private fun MenuSection.toModuleCategory(): ModuleCategory? = when (this) {
    MenuSection.COMBAT   -> ModuleCategory.COMBAT
    MenuSection.MOVEMENT -> ModuleCategory.MOVEMENT
    MenuSection.VISUAL   -> ModuleCategory.VISUAL
    MenuSection.PLAYER   -> ModuleCategory.PLAYER
    MenuSection.WORLD    -> ModuleCategory.WORLD
    MenuSection.MISC     -> ModuleCategory.MISC
    MenuSection.FRIENDS  -> null
    MenuSection.CONFIG   -> null
}


@Composable
private fun HileMenu(
    onClose               : () -> Unit,
    moduleVersion         : Int,
    onShortcutChanged     : () -> Unit,
    modifier              : Modifier = Modifier
) {
    var section by remember { mutableStateOf(MenuSection.COMBAT) }
    val cat  = section.toModuleCategory()
    val mods = remember(moduleVersion, cat) {
        cat?.let { ModuleManager.byCategory(it) } ?: emptyList()
    }
    val relayActive by SessionManager.isActive.collectAsState()

    Box(
        modifier = modifier
            .fillMaxHeight()
            .width(300.dp)
            .background(
                Brush.verticalGradient(
                    listOf(RubidiumBackground.copy(alpha = 0.96f), RubidiumSurface.copy(alpha = 0.96f))
                )
            )
            .border(1.dp, RubidiumOutlineStrong, RoundedCornerShape(topEnd = 16.dp, bottomEnd = 16.dp))
            .clip(RoundedCornerShape(topEnd = 16.dp, bottomEnd = 16.dp))
            .pointerInput(Unit) { detectTapGestures { } }
    ) {
        Column(modifier = Modifier.fillMaxSize()) {

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(RubidiumSurface)
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Eclient",
                        fontSize = 18.sp, fontWeight = FontWeight.ExtraBold,
                        color = RubidiumOnBackground)
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(20.dp))
                            .background(if (relayActive) RubidiumSuccess.copy(0.15f) else RubidiumError.copy(0.12f))
                            .border(1.dp,
                                if (relayActive) RubidiumSuccess.copy(0.5f) else RubidiumError.copy(0.4f),
                                RoundedCornerShape(20.dp))
                            .padding(horizontal = 8.dp, vertical = 3.dp)
                    ) {
                        Text(if (relayActive) "Connected" else "Disconnected",
                            fontSize = 9.sp,
                            color = if (relayActive) RubidiumSuccess else RubidiumError,
                            fontWeight = FontWeight.SemiBold)
                    }
                }
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .background(RubidiumError.copy(0.12f))
                        .border(1.dp, RubidiumError.copy(0.4f), CircleShape)
                        .clickable { onClose() },
                    contentAlignment = Alignment.Center
                ) {
                    Text("x", color = RubidiumError, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                }
            }

            HorizontalDivider(color = RubidiumOutlineStrong)

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(RubidiumSurface.copy(0.5f))
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                MenuSection.entries.forEach { s ->
                    val sel = s == section
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(50.dp))
                            .background(if (sel) RubidiumSurfaceRaised else Color.Transparent)
                            .border(1.dp,
                                if (sel) RubidiumOutlineStrong else RubidiumOutline,
                                RoundedCornerShape(50.dp))
                            .clickable { section = s }
                            .padding(horizontal = 14.dp, vertical = 6.dp)
                    ) {
                        Text(s.displayName, fontSize = 11.sp,
                            color = if (sel) RubidiumOnBackground else RubidiumOnSurface,
                            fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal)
                    }
                }            }

            HorizontalDivider(color = RubidiumOutlineStrong)

            Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
                if (section == MenuSection.CONFIG) {
                    ConfigSection()
                } else if (section == MenuSection.FRIENDS) {
                    FriendsSection()
                } else if (mods.isEmpty()) {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text("No modules yet", fontSize = 11.sp, color = RubidiumOnSurfaceDim)
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(5.dp),
                        contentPadding = PaddingValues(vertical = 8.dp)
                    ) {
                        items(mods) { mod ->
                            ModuleCard(module = mod, onShortcutChanged = onShortcutChanged)
                        }
                    }
                }
            }
        }
    }
}


// ─────────────────────────────────────────────────────────────────────────
// Config / Friends sections (shared by both menus)
// ─────────────────────────────────────────────────────────────────────────

@Composable
private fun ConfigSection() {
    val scope = rememberCoroutineScope()
    val profiles      by Config.profiles.collectAsState(initial = emptyList())
    val activeProfile by Config.activeProfile.collectAsState(initial = null)
    var newName by remember { mutableStateOf("") }

    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 10.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedTextField(
                value = newName,
                onValueChange = { newName = it },
                singleLine = true,
                placeholder = { Text("Profile name", fontSize = 11.sp, color = RubidiumOnSurfaceDim) },
                modifier = Modifier.weight(1f),
                textStyle = androidx.compose.ui.text.TextStyle(fontSize = 12.sp, color = RubidiumOnSurface),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor   = RubidiumAccentLight,
                    unfocusedBorderColor = RubidiumOutlineStrong,
                    focusedContainerColor   = RubidiumBackground,
                    unfocusedContainerColor = RubidiumBackground
                )
            )
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(RubidiumAccent)
                    .border(1.dp, RubidiumOutlineStrong, RoundedCornerShape(8.dp))
                    .clickable {
                        val trimmed = newName.trim()
                        if (trimmed.isNotEmpty()) {
                            scope.launch { Config.save(trimmed) }
                            newName = ""
                        }
                    }
                    .padding(horizontal = 14.dp, vertical = 12.dp)
            ) {
                Text("Save", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = RubidiumOnBackground)
            }
        }

        HorizontalDivider(color = RubidiumOutlineStrong)

        if (profiles.isEmpty()) {
            Box(modifier = Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                Text("No saved profiles yet.", fontSize = 12.sp, color = RubidiumOnSurfaceDim)
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                items(profiles) { profile ->
                    ConfigProfileRow(
                        name     = profile.name,
                        active   = profile.name == activeProfile,
                        onLoad   = { scope.launch { Config.load(profile.name) } },
                        onDelete = { scope.launch { Config.delete(profile.name) } }
                    )
                }
            }
        }
    }
}

@Composable
private fun ConfigProfileRow(
    name    : String,
    active  : Boolean,
    onLoad  : () -> Unit,
    onDelete: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(if (active) RubidiumSurfaceVar else RubidiumSurface)
            .border(1.dp,
                if (active) RubidiumAccentLight.copy(0.6f) else RubidiumOutline,
                RoundedCornerShape(10.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            name,
            fontSize = 13.sp,
            color = RubidiumOnBackground,
            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton(onClick = onLoad, colors = ButtonDefaults.textButtonColors(contentColor = RubidiumAccentLight)) {
                Text("Load", fontSize = 11.sp)
            }
            TextButton(onClick = onDelete, colors = ButtonDefaults.textButtonColors(contentColor = RubidiumError)) {
                Text("Del", fontSize = 11.sp)
            }
        }
    }
}


@Composable
private fun FriendsSection() {
    var newName by remember { mutableStateOf("") }
    var friends by remember { mutableStateOf(FriendManager.getAll()) }

    fun refresh() { friends = FriendManager.getAll() }

    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 10.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedTextField(
                value = newName,
                onValueChange = { newName = it },
                singleLine = true,
                placeholder = { Text("Player name", fontSize = 11.sp, color = RubidiumOnSurfaceDim) },
                modifier = Modifier.weight(1f),
                textStyle = androidx.compose.ui.text.TextStyle(fontSize = 12.sp, color = RubidiumOnSurface),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor   = RubidiumAccentLight,
                    unfocusedBorderColor = RubidiumOutlineStrong,
                    focusedContainerColor   = RubidiumBackground,
                    unfocusedContainerColor = RubidiumBackground
                )
            )
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(RubidiumAccent)
                    .border(1.dp, RubidiumOutlineStrong, RoundedCornerShape(8.dp))
                    .clickable {
                        val trimmed = newName.trim()
                        if (trimmed.isNotEmpty()) {
                            FriendManager.addFriend(trimmed)
                            newName = ""
                            refresh()
                        }
                    }
                    .padding(horizontal = 14.dp, vertical = 12.dp)
            ) {
                Text("Add", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = RubidiumOnBackground)
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                "${friends.size} friends • never attacked by the client",
                fontSize = 10.sp,
                color = RubidiumOnSurfaceDim
            )
            if (friends.isNotEmpty()) {
                TextButton(
                    onClick = { FriendManager.clear(); refresh() },
                    colors = ButtonDefaults.textButtonColors(contentColor = RubidiumError)
                ) {
                    Text("Clear all", fontSize = 11.sp)
                }
            }
        }

        HorizontalDivider(color = RubidiumOutlineStrong)

        if (friends.isEmpty()) {
            Box(modifier = Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                Text("No friends added yet.", fontSize = 12.sp, color = RubidiumOnSurfaceDim)
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                items(friends) { name ->
                    FriendRow(
                        name     = name,
                        onRemove = { FriendManager.removeFriend(name); refresh() }
                    )
                }
            }
        }
    }
}

@Composable
private fun FriendRow(name: String, onRemove: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(RubidiumSurface)
            .border(1.dp, RubidiumOutline, RoundedCornerShape(10.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            name,
            fontSize = 13.sp,
            color = RubidiumOnBackground,
            fontWeight = FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        TextButton(onClick = onRemove, colors = ButtonDefaults.textButtonColors(contentColor = RubidiumError)) {
            Text("Remove", fontSize = 11.sp)
        }
    }
}


// ─────────────────────────────────────────────────────────────────────────
// Module card + settings rows (Classic menu)
// ─────────────────────────────────────────────────────────────────────────

/**
 * Module card in the Classic menu — opens its settings in place. Dialog() is
 * deliberately NOT used: Dialog() opens its own platform window and needs an
 * Activity window, while this menu runs inside a window added by
 * OverlayService (a Service) through WindowManager.addView.
 */
@Composable
private fun ModuleCard(module: BaseModule, onShortcutChanged: () -> Unit) {
    var enabled  by remember { mutableStateOf(module.isEnabled) }
    var expanded by remember { mutableStateOf(false) }
    LaunchedEffect(module) { module.enabledFlow.collect { enabled = it } }

    val cardBg = when {
        expanded -> RubidiumModuleExpanded
        enabled  -> RubidiumModuleActive
        else     -> RubidiumSurface
    }
    val borderColor = when {
        enabled -> RubidiumModuleActiveBorder
        else    -> RubidiumOutlineStrong
    }
    val textColor = if (enabled) RubidiumModuleActiveText else RubidiumOnSurface

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .animateContentSize(animationSpec = tween(280, easing = FastOutSlowInEasing))
            .clip(RoundedCornerShape(11.dp))
            .background(cardBg)
            .border(if (enabled) 1.5.dp else 1.dp, borderColor, RoundedCornerShape(11.dp))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable {
                    if (module.settings.isNotEmpty()) expanded = !expanded
                    else ModuleManager.toggle(module)
                }
                .padding(horizontal = 14.dp, vertical = 11.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                module.name,
                fontSize = 13.sp,
                fontWeight = if (enabled) FontWeight.Bold else FontWeight.Medium,
                color = textColor,
                modifier = Modifier.weight(1f)
            )
            Switch(
                checked = enabled,
                onCheckedChange = { ModuleManager.toggle(module); onShortcutChanged() },
                colors = SwitchDefaults.colors(
                    checkedTrackColor   = RubidiumModuleActiveBorder,
                    checkedThumbColor   = RubidiumOnBackground,
                    uncheckedTrackColor = RubidiumOutlineStrong,
                    uncheckedThumbColor = RubidiumBackground
                ),
                modifier = Modifier
                    .scale(0.8f)
                    .height(18.dp)
            )
        }

        AnimatedVisibility(
            visible = expanded && module.settings.isNotEmpty(),
            enter   = expandVertically(
                          animationSpec = tween(320, easing = FastOutSlowInEasing),
                          expandFrom    = Alignment.Top
                      ) + fadeIn(animationSpec = tween(280, delayMillis = 40, easing = LinearOutSlowInEasing)),
            exit    = shrinkVertically(
                          animationSpec = tween(260, easing = FastOutSlowInEasing),
                          shrinkTowards = Alignment.Top
                      ) + fadeOut(animationSpec = tween(160, easing = LinearEasing))
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(RubidiumBackground.copy(alpha = 0.6f))
                    .padding(horizontal = 14.dp, vertical = 11.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                module.settings.forEach { s ->
                    SettingRow(setting = s, onShortcutChanged = onShortcutChanged)
                }
            }
        }
    }
}


@Composable
private fun SettingRow(setting: ModuleSetting<*>, onShortcutChanged: () -> Unit) {
    when (setting) {
        is FloatSetting -> {
            var v by remember { mutableFloatStateOf(setting.value) }
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(setting.name, fontSize = 12.sp, color = RubidiumOnSurface)
                    Text("%.2f".format(v), fontSize = 12.sp, color = RubidiumAccentLight,
                        fontWeight = FontWeight.SemiBold)
                }
                Slider(
                    value = v,
                    onValueChange = { v = it; setting.value = it },
                    valueRange = setting.min..setting.max,
                    modifier = Modifier.height(24.dp),
                    colors = SliderDefaults.colors(
                        thumbColor         = RubidiumAccentLight,
                        activeTrackColor   = RubidiumAccent,
                        inactiveTrackColor = RubidiumOutlineStrong
                    )
                )
            }
        }
        is IntSetting -> {
            var v by remember { mutableFloatStateOf(setting.value.toFloat()) }
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(setting.name, fontSize = 12.sp, color = RubidiumOnSurface)
                    Text(v.roundToInt().toString(), fontSize = 12.sp, color = RubidiumAccentLight,
                        fontWeight = FontWeight.SemiBold)
                }
                // FIX (donma/çökme): steps = (max - min - 1) aralığı geniş olan
                // ayarlarda Compose Slider'a on binlerce ayrık tık noktası
                // veriyordu. Slider bunları hesaplayıp her recomposition'da
                // çizmeye çalışınca ana thread'i kilitleyip ekranın
                // donmasına/uygulamanın çökmesine yol açıyordu. Aralık küçükse
                // (<= 100) ayrık adım tutmanın bir faydası var (elle hassas
                // seçim), büyükse sürekli (steps = 0) sürgüye geçip değeri
                // onValueChange'de zaten yuvarlıyoruz — görsel/işlevsel fark
                // yok, performans riski sıfır.
                val rawSteps = setting.max - setting.min - 1
                val steps = if (rawSteps in 1..100) rawSteps else 0
                Slider(
                    value = v,
                    onValueChange = { v = it; setting.value = it.roundToInt() },
                    valueRange = setting.min.toFloat()..setting.max.toFloat(),
                    steps = steps,
                    modifier = Modifier.height(24.dp),
                    colors = SliderDefaults.colors(
                        thumbColor         = RubidiumAccentLight,
                        activeTrackColor   = RubidiumAccent,
                        inactiveTrackColor = RubidiumOutlineStrong
                    )
                )
            }
        }
        is BoolSetting -> {
            var v by remember { mutableStateOf(setting.value) }
            val isShortcut = setting.name == "Shortcut"
            Row(
                Modifier.fillMaxWidth().padding(vertical = 2.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(setting.name, fontSize = 12.sp, color = RubidiumOnSurface)
                if (isShortcut) {
                    ShortcutToggle(checked = v) {
                        v = it; setting.value = it; onShortcutChanged()
                    }
                } else {
                    Switch(
                        checked = v,
                        onCheckedChange = { v = it; setting.value = it },
                        colors = SwitchDefaults.colors(
                            checkedTrackColor   = RubidiumAccent,
                            checkedThumbColor   = RubidiumOnBackground,
                            uncheckedTrackColor = RubidiumOutlineStrong,
                            uncheckedThumbColor = RubidiumBackground
                        )
                    )
                }
            }
        }
        is EnumSetting<*> -> {
            @Suppress("UNCHECKED_CAST")
            val es = setting as EnumSetting<Enum<*>>
            var sel by remember { mutableStateOf(es.value) }
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(es.name, fontSize = 12.sp, color = RubidiumOnSurface)
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.horizontalScroll(rememberScrollState())
                ) {
                    es.values.forEach { opt ->
                        val isSel = sel == opt
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(50.dp))
                                .background(if (isSel) RubidiumSurfaceRaised else RubidiumBackground)
                                .border(1.dp,
                                    if (isSel) RubidiumOutlineStrong else RubidiumOutline,
                                    RoundedCornerShape(50.dp))
                                .clickable { sel = opt; es.value = opt }
                                .padding(horizontal = 14.dp, vertical = 6.dp)
                        ) {
                            Text(
                                es.labelOf(opt),
                                fontSize = 11.sp,
                                color = if (isSel) RubidiumOnBackground else RubidiumOnSurface,
                                fontWeight = if (isSel) FontWeight.SemiBold else FontWeight.Normal
                            )
                        }
                    }
                }
            }
        }
        is StringSetting -> {
            var v by remember { mutableStateOf(setting.value) }
            Row(
                Modifier.fillMaxWidth().padding(vertical = 2.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(setting.name, fontSize = 12.sp, color = RubidiumOnSurface,
                    modifier = Modifier.weight(0.4f))
                OutlinedTextField(
                    value = v,
                    onValueChange = { v = it; setting.value = it },
                    singleLine = true,
                    modifier = Modifier.weight(0.6f).height(40.dp),
                    textStyle = androidx.compose.ui.text.TextStyle(fontSize = 11.sp, color = RubidiumOnSurface),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor   = RubidiumAccentLight,
                        unfocusedBorderColor = RubidiumOutlineStrong,
                        focusedContainerColor   = RubidiumBackground,
                        unfocusedContainerColor = RubidiumBackground
                    )
                )
            }
        }
        else -> {}
    }
}

@Composable
private fun ShortcutToggle(checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(50.dp))
            .background(if (checked) RubidiumSurfaceRaised else Color.Transparent)
            .border(1.5.dp,
                if (checked) RubidiumOutlineStrong else RubidiumOutline,
                RoundedCornerShape(50.dp))
            .clickable { onCheckedChange(!checked) }
            .padding(horizontal = 14.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            if (checked) "On" else "Off",
            fontSize = 11.sp,
            color = if (checked) RubidiumOnBackground else RubidiumOnSurfaceDim,
            fontWeight = if (checked) FontWeight.SemiBold else FontWeight.Normal
        )
    }
}


// ─────────────────────────────────────────────────────────────────────────
// Compact module search field — embedded in the CS:GO header bar between
// the title and the close button (results render in ModuleSearchPanel).
// ─────────────────────────────────────────────────────────────────────────
@Composable
private fun MenuSearchHeader(
    query         : String,
    onQueryChange : (String) -> Unit,
    modifier      : Modifier = Modifier
) {
    OutlinedTextField(
        value = query,
        onValueChange = onQueryChange,
        singleLine = true,
        placeholder = {
            Text(
                "Search modules…",
                fontSize = 10.sp,
                color = RubidiumOnSurfaceDim
            )
        },
        trailingIcon = if (query.isNotBlank()) {
            {
                Text(
                    "×",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    color = RubidiumOnSurfaceDim,
                    modifier = Modifier
                        .clip(CircleShape)
                        .clickable { onQueryChange("") }
                        .padding(4.dp)
                )
            }
        } else null,
        modifier = modifier.height(38.dp),
        textStyle = androidx.compose.ui.text.TextStyle(
            fontSize = 11.sp, color = RubidiumOnSurface
        ),
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor      = RubidiumAccentLight,
            unfocusedBorderColor    = RubidiumOutlineStrong,
            focusedContainerColor   = RubidiumBackground,
            unfocusedContainerColor = RubidiumBackground
        )
    )
}

/**
 * Search results: every module whose name (or category) matches the query,
 * with a category chip and a working toggle — replaces the menu content
 * while a query is typed.
 */
@Composable
private fun ModuleSearchPanel(
    query             : String,
    moduleVersion     : Int,
    onShortcutChanged : () -> Unit
) {
    val results = remember(query, moduleVersion) {
        val q = query.trim().lowercase()
        ModuleManager.getAll()
            .filter {
                it.name.lowercase().contains(q) ||
                it.category.displayName.lowercase().contains(q)
            }
            .sortedWith(compareBy({ it.category.ordinal }, { it.name.lowercase() }))
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(RubidiumBackground.copy(alpha = 0.9f))
            .border(1.dp, RubidiumOutline)
            .pointerInput(Unit) { detectTapGestures { } }
            .padding(horizontal = 10.dp, vertical = 8.dp)
    ) {
        Text(
            "${results.size} match${if (results.size == 1) "" else "es"}",
            fontSize = 10.sp,
            color = RubidiumOnSurfaceDim,
            modifier = Modifier.padding(bottom = 6.dp)
        )
        if (results.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("No modules match \"$query\"", fontSize = 12.sp, color = RubidiumOnSurfaceDim)
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                items(results) { mod ->
                    SearchResultRow(module = mod, onShortcutChanged = onShortcutChanged)
                }
            }
        }
    }
}

@Composable
private fun SearchResultRow(module: BaseModule, onShortcutChanged: () -> Unit) {
    var enabled by remember { mutableStateOf(module.isEnabled) }
    LaunchedEffect(module) { module.enabledFlow.collect { enabled = it } }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(if (enabled) RubidiumModuleActive else RubidiumSurface)
            .border(
                if (enabled) 1.5.dp else 1.dp,
                if (enabled) RubidiumModuleActiveBorder else RubidiumOutlineStrong,
                RoundedCornerShape(10.dp)
            )
            .clickable { ModuleManager.toggle(module); onShortcutChanged() }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(
            module.name,
            fontSize = 13.sp,
            fontWeight = if (enabled) FontWeight.Bold else FontWeight.Medium,
            color = if (enabled) RubidiumModuleActiveText else RubidiumOnSurface,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        // Category chip — the search points out where the module lives.
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(50.dp))
                .background(RubidiumBackground)
                .border(1.dp, RubidiumOutlineStrong, RoundedCornerShape(50.dp))
                .padding(horizontal = 8.dp, vertical = 3.dp)
        ) {
            Text(
                module.category.displayName.uppercase(),
                fontSize = 9.sp,
                fontWeight = FontWeight.SemiBold,
                color = RubidiumAccentLight
            )
        }
        Switch(
            checked = enabled,
            onCheckedChange = { ModuleManager.toggle(module); onShortcutChanged() },
            colors = SwitchDefaults.colors(
                checkedTrackColor   = RubidiumModuleActiveBorder,
                checkedThumbColor   = RubidiumOnBackground,
                uncheckedTrackColor = RubidiumOutlineStrong,
                uncheckedThumbColor = RubidiumBackground
            ),
            modifier = Modifier.scale(0.8f).height(18.dp)
        )
    }
}


// ─────────────────────────────────────────────────────────────────────────
// Module settings popup — a service-safe fake Dialog: a full-screen scrim
// plus a centred card drawn INSIDE the same Compose tree, so it works in a
// window added by a Service (a real Dialog() would need an Activity window).
// ─────────────────────────────────────────────────────────────────────────

// Hangi modülün ayar penceresi ortada açık — tek bir global tutucu: aynı anda
// sadece bir modülün ayar kutusu ekranın ortasında görünsün. Bir BaseModule
// referansı tutmak state restore gerektirmediği için (overlay Service her
// zaman canlı) sorun değil.
private object SettingsPopupHost {
    var current by mutableStateOf<BaseModule?>(null)
        private set

    fun open(module: BaseModule) { current = module }
    fun toggle(module: BaseModule) { current = if (current === module) null else module }
    fun close() { current = null }
}

@Composable
private fun ModuleSettingsPopup(
    module            : BaseModule,
    onShortcutChanged : () -> Unit,
    onDismiss         : () -> Unit,
    // Frame colors default to the pastel palette; a menu can pass its own
    // values (the CS:GO window does) without duplicating the popup.
    headerBrushTop    : Color = RubidiumSurfaceVar,
    headerBrushBottom : Color = RubidiumSurface,
    panelBrushTop     : Color = RubidiumSurface,
    panelBrushBottom  : Color = RubidiumBackground,
    borderColor       : Color = RubidiumOutlineStrong,
    glowColor         : Color = RubidiumAccent.copy(alpha = 0.35f),
    titleColor        : Color = RubidiumOnBackground,
    mutedColor        : Color = RubidiumOnSurfaceDim
) {
    val screenHeightDp = LocalConfiguration.current.screenHeightDp.dp
    val maxPopupHeight = (screenHeightDp - 120.dp).coerceAtLeast(160.dp)

    // Scrim: dışarı tıklanınca kapansın, ama arkadaki menüye tıklamayı
    // sızdırmasın (pointerInput ile tüketiliyor zaten clickable üstünden).
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(RubidiumOnBackground.copy(alpha = 0.45f))
            .pointerInput(module) { detectTapGestures { onDismiss() } },
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .widthIn(min = 220.dp, max = 300.dp)
                .heightIn(max = maxPopupHeight)
                .shadow(10.dp, RoundedCornerShape(14.dp), ambientColor = glowColor, spotColor = glowColor)
                .clip(RoundedCornerShape(14.dp))
                .background(Brush.verticalGradient(listOf(panelBrushTop, panelBrushBottom)))
                .border(1.dp, borderColor, RoundedCornerShape(14.dp))
                // Kart içine tıklamalar dışarıdaki dismiss'i tetiklemesin.
                .pointerInput(module) { detectTapGestures { } }
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Brush.verticalGradient(listOf(headerBrushTop, headerBrushBottom)))
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    module.name,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.ExtraBold,
                    color = titleColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    "\u2715",
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    color = titleColor,
                    modifier = Modifier
                        .clickable { onDismiss() }
                        .padding(4.dp)
                )
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (module.settings.isEmpty()) {
                    Text("This module has no settings", fontSize = 11.sp, color = mutedColor)
                } else {
                    module.settings.forEach { s ->
                        SettingRow(setting = s, onShortcutChanged = onShortcutChanged)
                    }
                }
            }
        }
    }
}


// ─────────────────────────────────────────────────────────────────────────
// CS:GO style click GUI — layout idea follows WClient's OverlayClickGUI
// (centered window, category tab sidebar, module rows), restyled to the
// pastel-yellow theme. Own in-window module search, plus the Config and
// Friends sections from the classic menu as sidebar tabs. Settings reuse
// the service-safe popup above.
// ─────────────────────────────────────────────────────────────────────────
private enum class CsgoTab(val display: String, val category: ModuleCategory?) {
    COMBAT("Combat", ModuleCategory.COMBAT),
    MOVEMENT("Movement", ModuleCategory.MOVEMENT),
    VISUAL("Visual", ModuleCategory.VISUAL),
    PLAYER("Player", ModuleCategory.PLAYER),
    WORLD("World", ModuleCategory.WORLD),
    MISC("Misc", ModuleCategory.MISC),
    CONFIG("Config", null),
    FRIENDS("Friends", null)
}

@Composable
private fun CsgoSidebarTab(label: String, selected: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(6.dp))
            .background(if (selected) RubidiumAccent.copy(0.45f) else Color.Transparent)
            .border(
                1.dp,
                if (selected) RubidiumOutlineStrong else Color.Transparent,
                RoundedCornerShape(6.dp)
            )
            .clickable { onClick() }
            .padding(horizontal = 10.dp, vertical = 7.dp)
    ) {
        Text(
            label.uppercase(),
            fontSize = 10.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            color = if (selected) RubidiumOnBackground else RubidiumOnSurfaceDim,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun CsgoMenu(
    onClose           : () -> Unit,
    moduleVersion     : Int,
    onShortcutChanged : () -> Unit,
    modifier          : Modifier = Modifier
) {
    val cfg  = LocalConfiguration.current
    val winW = (cfg.screenWidthDp.dp - 28.dp).coerceAtMost(620.dp)
    val winH = (cfg.screenHeightDp.dp - 36.dp).coerceAtMost(360.dp)

    var tab by remember { mutableStateOf(CsgoTab.COMBAT) }
    var searchQuery by remember { mutableStateOf("") }
    val mods = remember(moduleVersion, tab) {
        tab.category?.let { ModuleManager.byCategory(it) } ?: emptyList()
    }
    val searching = searchQuery.isNotBlank()

    Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            modifier = Modifier
                .width(winW)
                .height(winH)
                .shadow(12.dp, RoundedCornerShape(14.dp))
                .clip(RoundedCornerShape(14.dp))
                .background(RubidiumBackground.copy(alpha = 0.97f))
                .border(1.dp, RubidiumOutlineStrong, RoundedCornerShape(14.dp))
                // Panel taps must not close the menu (root closes on outside taps).
                .pointerInput(Unit) { detectTapGestures { } }
        ) {
            // ── Header bar: title on the left, close on the right, and the
            //    module search field embedded in the space between them. ──
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(RubidiumSurface)
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    "ECLIENT",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.ExtraBold,
                    color = RubidiumAccentLight
                )
                MenuSearchHeader(
                    query = searchQuery,
                    onQueryChange = { q ->
                        searchQuery = q
                        if (q.isNotBlank()) SettingsPopupHost.close()
                    },
                    modifier = Modifier.weight(1f)
                )
                Box(
                    modifier = Modifier
                        .size(26.dp)
                        .clip(CircleShape)
                        .background(RubidiumError.copy(0.12f))
                        .border(1.dp, RubidiumError.copy(0.4f), CircleShape)
                        .clickable { onClose() },
                    contentAlignment = Alignment.Center
                ) {
                    Text("x", color = RubidiumError, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
            }

            HorizontalDivider(color = RubidiumOutlineStrong)

            Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
                if (searching) {
                    ModuleSearchPanel(
                        query             = searchQuery,
                        moduleVersion     = moduleVersion,
                        onShortcutChanged = onShortcutChanged
                    )
                } else {
                    // ── Category sidebar + content ──
                    Row(modifier = Modifier.fillMaxSize()) {
                        Column(
                            modifier = Modifier
                                .width(92.dp)
                                .fillMaxHeight()
                                .background(RubidiumSurfaceVar.copy(alpha = 0.55f))
                                .border(1.dp, RubidiumOutline)
                                .verticalScroll(rememberScrollState())
                                .padding(horizontal = 6.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            CsgoTab.entries.forEach { t ->
                                if (t == CsgoTab.CONFIG) {
                                    // Divider separates module categories from sections
                                    HorizontalDivider(
                                        color = RubidiumOutlineStrong,
                                        modifier = Modifier.padding(vertical = 3.dp)
                                    )
                                }
                                CsgoSidebarTab(label = t.display, selected = tab == t) { tab = t }
                            }
                        }

                        when (tab) {
                            CsgoTab.CONFIG -> Box(
                                Modifier.weight(1f).fillMaxHeight()
                                    .padding(horizontal = 10.dp, vertical = 8.dp)
                            ) { ConfigSection() }
                            CsgoTab.FRIENDS -> Box(
                                Modifier.weight(1f).fillMaxHeight()
                                    .padding(horizontal = 10.dp, vertical = 8.dp)
                            ) { FriendsSection() }
                            else -> Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight()
                                    .padding(horizontal = 10.dp, vertical = 8.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        tab.display.uppercase(),
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.ExtraBold,
                                        color = RubidiumOnBackground
                                    )
                                    Text(
                                        "${mods.size} modules",
                                        fontSize = 9.sp,
                                        color = RubidiumOnSurfaceDim
                                    )
                                }

                                if (mods.isEmpty()) {
                                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                        Text("No modules yet", fontSize = 10.sp, color = RubidiumOnSurfaceDim)
                                    }
                                } else {
                                    LazyColumn(
                                        modifier = Modifier.fillMaxSize(),
                                        verticalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        items(mods) { mod ->
                                            CsgoModuleRow(module = mod, onShortcutChanged = onShortcutChanged)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Module settings popup — service-safe fake-Dialog, themed to match.
        val popupModule = SettingsPopupHost.current
        if (popupModule != null) {
            ModuleSettingsPopup(
                module            = popupModule,
                onShortcutChanged = onShortcutChanged,
                onDismiss         = { SettingsPopupHost.close() },
                headerBrushTop    = RubidiumSurfaceVar,
                headerBrushBottom = RubidiumSurface,
                panelBrushTop     = RubidiumBackground,
                panelBrushBottom  = RubidiumSurface,
                borderColor       = RubidiumOutlineStrong,
                glowColor         = RubidiumAccent.copy(alpha = 0.35f),
                titleColor        = RubidiumOnBackground,
                mutedColor        = RubidiumOnSurfaceDim
            )
        }
    }
}

@Composable
private fun CsgoModuleRow(module: BaseModule, onShortcutChanged: () -> Unit) {
    var enabled by remember { mutableStateOf(module.isEnabled) }
    val popupModule  = SettingsPopupHost.current
    val isPopupOpen  = popupModule === module
    LaunchedEffect(module) { module.enabledFlow.collect { enabled = it } }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(6.dp))
            .background(
                when {
                    isPopupOpen -> RubidiumAccent.copy(0.45f)
                    enabled     -> RubidiumModuleActive
                    else        -> RubidiumSurface
                }
            )
            .border(
                1.dp,
                when {
                    isPopupOpen -> RubidiumAccentLight
                    enabled     -> RubidiumModuleActiveBorder
                    else        -> RubidiumOutlineStrong
                },
                RoundedCornerShape(6.dp)
            )
            .clickable { ModuleManager.toggle(module); onShortcutChanged() }
            .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            module.name,
            fontSize = 12.sp,
            fontWeight = if (enabled) FontWeight.Bold else FontWeight.Medium,
            color = if (enabled) RubidiumModuleActiveText else RubidiumOnSurface,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        if (module.settings.isNotEmpty()) {
            Text(
                "⚙",   // open the (service-safe) module settings popup
                fontSize = 12.sp,
                color = RubidiumOnSurfaceDim,
                modifier = Modifier
                    .clickable { SettingsPopupHost.toggle(module) }
                    .padding(2.dp)
            )
        }
        Text(
            if (enabled) "ON" else "OFF",
            fontSize = 10.sp,
            fontWeight = FontWeight.ExtraBold,
            color = if (enabled) RubidiumAccentLight else RubidiumOnSurfaceDim
        )
    }
}
