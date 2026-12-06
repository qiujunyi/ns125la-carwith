package com.ns125la.carwith.ui

import android.Manifest
import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.provider.Settings
import android.transition.TransitionManager
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.ns125la.carwith.R
import com.ns125la.carwith.config.AppPrefs
import com.ns125la.carwith.config.WifiQrParser
import com.ns125la.carwith.databinding.ActivityMainBinding
import com.ns125la.carwith.display.VirtualDisplayManager
import com.ns125la.carwith.service.CastingForegroundService
import rikka.shizuku.Shizuku
import kotlin.math.hypot
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: AppPrefs
    private lateinit var displayHelper: VirtualDisplayManager

    private var castService: CastingForegroundService? = null
    private var previewSurface: Surface? = null
    private var breathingAnimator: AnimatorSet? = null

    private var landscapeLayout = false
    private var originalDockBackground: android.graphics.drawable.Drawable? = null
    private var originalOrientationTint: ColorStateList? = null

    private var downX = 0f
    private var downY = 0f
    private var hasCheckedInitialShizuku = false

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        castService?.appendExternalLog("权限结果: $results")
        renderCastState(castService?.castState ?: CastingForegroundService.CastState.IDLE)
        castService?.startBleAutoPreConnect()
    }

    private val cameraPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            launchWifiQrScanner()
        } else {
            Toast.makeText(this, "需要相机权限才能扫码连接仪表", Toast.LENGTH_LONG).show()
        }
    }

    private val qrScanLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode != RESULT_OK) return@registerForActivityResult
        val raw = result.data?.getStringExtra(QrScanActivity.EXTRA_QR_RESULT)
            ?: return@registerForActivityResult
        handleScannedWifiAndConnect(raw)
    }

    private val shizukuPermListener = Shizuku.OnRequestPermissionResultListener { _, grantResult ->
        runOnUiThread {
            val msg = if (grantResult == PackageManager.PERMISSION_GRANTED) {
                "Shizuku 授权成功"
            } else {
                "Shizuku 授权被拒绝"
            }
            castService?.appendExternalLog(msg)
            renderCastState(castService?.castState ?: CastingForegroundService.CastState.IDLE)
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
    }

    private var phonePortrait = true

    private val serviceConn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as CastingForegroundService.LocalBinder
            castService = binder.getService().apply {
                stateListener = { state ->
                    runOnUiThread { renderCastState(state) }
                }
                errorListener = { msg ->
                    runOnUiThread {
                        Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                    }
                }
                bindConflictListener = { port, msg ->
                    runOnUiThread {
                        showPortConflictDialog(port, msg)
                    }
                }
                displaySizeListener = { w, h, _ ->
                    runOnUiThread {
                        renderOrientation(phonePortrait)
                        updatePreviewAspectRatio(w, h)
                        updatePlaceholderVisibility()
                    }
                }
            }
            val svc = castService ?: return
            svc.setPhonePortraitPreview(phonePortrait)
            svc.setPreviewSurface(previewSurface)
            renderCastState(svc.castState)
            renderOrientation(phonePortrait)
            updatePreviewAspectRatio(svc.currentWidth, svc.currentHeight, animate = false)
            updatePlaceholderVisibility()
            svc.appendExternalLog("主界面已连接前台投屏服务")

            // Auto-launch Amap in portrait mode on cold entry when idle and Shizuku is ready
            if (svc.castState == CastingForegroundService.CastState.IDLE &&
                !svc.isVirtualDisplayActive &&
                svc.isShizukuReady()
            ) {
                svc.setOrientation(true)
                svc.launchAmapOnVirtualDisplay()
                updatePlaceholderVisibility()
            }
            svc.startBleAutoPreConnect()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            castService = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        phonePortrait = savedInstanceState?.getBoolean("phonePortrait", true) ?: true
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.tvHeaderTitle.visibility = if (resources.getBoolean(R.bool.show_header_title)) {
            View.VISIBLE
        } else {
            View.GONE
        }

        prefs = AppPrefs(this)
        displayHelper = VirtualDisplayManager(this)
        runCatching { Shizuku.addRequestPermissionResultListener(shizukuPermListener) }

        requestNeededPermissions()

        val svcIntent = Intent(this, CastingForegroundService::class.java)
        ContextCompat.startForegroundService(this, svcIntent)
        bindService(svcIntent, serviceConn, Context.BIND_AUTO_CREATE)

        setupClicks()
        setupFloatingShadow()
        setupPreviewAndTouch()
        renderCastState(CastingForegroundService.CastState.IDLE)

        checkInitialShizukuAuthorization()
    }

    private fun checkInitialShizukuAuthorization() {
        if (!prefs.hasSeenGuide) {
            startActivity(Intent(this, GuideActivity::class.java))
            return
        }
        if (hasCheckedInitialShizuku) return
        hasCheckedInitialShizuku = true
        if (!displayHelper.isShizukuReady()) {
            val intent = Intent(this, SettingsActivity::class.java).apply {
                putExtra(SettingsActivity.EXTRA_GUIDE_SHIZUKU, true)
            }
            startActivity(intent)
        }
    }

    override fun onResume() {
        super.onResume()
        val svc = castService
        renderCastState(svc?.castState ?: CastingForegroundService.CastState.IDLE)
        if (prefs.hasSeenGuide && !hasCheckedInitialShizuku) {
            checkInitialShizukuAuthorization()
            return
        }
        // If user just returned from Settings after granting Shizuku, auto-launch Amap seamlessly
        if (svc != null &&
            svc.castState == CastingForegroundService.CastState.IDLE &&
            !svc.isVirtualDisplayActive &&
            svc.isShizukuReady()
        ) {
            svc.setOrientation(true)
            svc.launchAmapOnVirtualDisplay()
        }
        svc?.startBleAutoPreConnect()
    }

    private fun setupFloatingShadow() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val skyShadow = 0xFF1A6FA8.toInt()
            binding.previewCard.outlineAmbientShadowColor = skyShadow
            binding.previewCard.outlineSpotShadowColor = skyShadow
            binding.layoutActionDock.outlineAmbientShadowColor = skyShadow
            binding.layoutActionDock.outlineSpotShadowColor = skyShadow
        }
    }

    private fun setupClicks() {
        binding.btnScanConnect.setOnClickListener {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
            ) {
                launchWifiQrScanner()
            } else {
                cameraPermLauncher.launch(Manifest.permission.CAMERA)
            }
        }

        binding.btnSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        binding.btnToggleCast.setOnClickListener {
            val svc = castService ?: return@setOnClickListener
            val isPreConnectedPortrait =
                (svc.castState == CastingForegroundService.CastState.READY && svc.isPortraitMode) ||
                    (svc.castState == CastingForegroundService.CastState.STREAMING && svc.isStandbyCasting)
            val isWorking = !isPreConnectedPortrait && (
                svc.castState == CastingForegroundService.CastState.CONNECTING ||
                    svc.castState == CastingForegroundService.CastState.READY ||
                    svc.castState == CastingForegroundService.CastState.STREAMING
                )
            if (!isWorking) {
                if (!prefs.hasVehicleConfig) {
                    showScanRequiredDialog()
                    return@setOnClickListener
                }
                svc.startCasting(prefs.dashboardIp, prefs.ssid, prefs.passphrase)
                if (!svc.isVirtualDisplayActive && svc.isShizukuReady()) {
                    svc.launchAmapOnVirtualDisplay()
                }
            } else {
                svc.stopCasting()
            }
        }

        binding.btnToggleOrientation.setOnClickListener {
            val svc = castService ?: return@setOnClickListener
            setPhoneOrientation(!phonePortrait)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupPreviewAndTouch() {
        binding.previewStage.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val w = castService?.currentWidth ?: 960
            val h = castService?.currentHeight ?: 1840
            updatePreviewAspectRatio(w, h, animate = false)
        }

        binding.surfacePreview.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                previewSurface = holder.surface
                castService?.setPreviewSurface(holder.surface)
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                previewSurface = holder.surface
                castService?.setPreviewSurface(holder.surface)
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                previewSurface = null
                castService?.setPreviewSurface(null)
            }
        })

        binding.surfacePreview.setOnTouchListener { v, event ->
            val svc = castService ?: return@setOnTouchListener false
            if (!svc.isVirtualDisplayActive) return@setOnTouchListener false
            val vw = v.width.toFloat().coerceAtLeast(1f)
            val vh = v.height.toFloat().coerceAtLeast(1f)

            // Prefer real-time multi-touch injection (supports pinch-to-zoom & smooth drag)
            if (svc.injectMotionEvent(event, vw, vh)) {
                return@setOnTouchListener true
            }

            // Fallback to shell tap/swipe when direct binder injection is unavailable
            val fraction = svc.previewCropFraction
            val tx = (((event.x / vw) * fraction + (1f - fraction) / 2f) * svc.currentWidth).coerceIn(0f, svc.currentWidth.toFloat())
            val ty = ((event.y / vh) * svc.currentHeight).coerceIn(0f, svc.currentHeight.toFloat())
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = tx
                    downY = ty
                }
                MotionEvent.ACTION_UP -> {
                    if (hypot(tx - downX, ty - downY) < 20f) {
                        svc.injectTap(tx, ty)
                    } else {
                        svc.injectSwipe(downX, downY, tx, ty)
                    }
                }
            }
            true
        }
    }

    private fun updatePreviewAspectRatio(videoW: Int, videoH: Int, animate: Boolean = true) {
        val previewW = if (phonePortrait) (videoW * (castService?.previewCropFraction ?: 1f)).roundToInt().coerceAtLeast(1) else videoW
        val isPortrait = videoH > previewW
        val stageW = binding.previewStage.width - binding.previewStage.paddingLeft - binding.previewStage.paddingRight
        val stageH = binding.previewStage.height - binding.previewStage.paddingTop - binding.previewStage.paddingBottom
        if (stageW <= 0 || stageH <= 0 || videoW <= 0 || videoH <= 0) return

        binding.ridingSceneBg.setShowScooterScene(!isPortrait)
        val density = resources.displayMetrics.density
        binding.previewCard.radius = (if (landscapeLayout) 14 else 22) * density
        binding.previewCard.strokeWidth = (1.2f * density).roundToInt()
        binding.previewCard.cardElevation = 18 * density
        val videoRatio = previewW.toFloat() / videoH.toFloat()

        // Fit the original frame inside the available stage without stretching or cropping.
        val dock = binding.layoutActionDock
        val dockHeight = (54 * density).roundToInt()
        val dockGap = (10 * density).roundToInt()
        val sideWidth = (76 * density).roundToInt()
        val maxCardW = (stageW - if (landscapeLayout) sideWidth + dockGap else 0).coerceAtLeast(1)
        val maxCardH = (stageH - if (landscapeLayout) 0 else dockHeight + dockGap + (4 * density).roundToInt()).coerceAtLeast(1)
        val targetW: Int
        val targetH: Int
        if (maxCardW.toFloat() / maxCardH.toFloat() > videoRatio) {
            targetH = maxCardH
            targetW = (maxCardH * videoRatio).roundToInt().coerceIn(1, maxCardW)
        } else {
            targetW = maxCardW
            targetH = (maxCardW / videoRatio).roundToInt().coerceIn(1, maxCardH)
        }

        val lp = binding.previewCard.layoutParams as? FrameLayout.LayoutParams
            ?: FrameLayout.LayoutParams(targetW, targetH, Gravity.CENTER)

        val shadowInset = (14 * density).roundToInt()
        val shadowW = (targetW - shadowInset * 2).coerceAtLeast(1)
        val shadowH = (targetH - (8 * density).roundToInt()).coerceAtLeast(1)
        val shadowLp = binding.viewFloatingShadow.layoutParams as? FrameLayout.LayoutParams
            ?: FrameLayout.LayoutParams(shadowW, shadowH, Gravity.CENTER)

        if (lp.width != targetW || lp.height != targetH) {
            if (animate) {
                TransitionManager.beginDelayedTransition(binding.previewStage)
            }
            lp.width = targetW
            lp.height = targetH
            lp.gravity = Gravity.CENTER
            binding.previewCard.layoutParams = lp

            shadowLp.width = shadowW
            shadowLp.height = shadowH
            shadowLp.gravity = Gravity.CENTER
            binding.viewFloatingShadow.layoutParams = shadowLp
        }

        val dur = if (animate) 220L else 0L
        val groupShiftY = 0f
        binding.previewCardWrapper.animate().translationY(groupShiftY).setDuration(dur).start()
        binding.viewFloatingShadow.translationY = 14 * density
        binding.layoutActionDock.animate().translationY(groupShiftY).setDuration(dur).start()

        // Match bottom action dock width to previewCard width for clean visual alignment
        val dockLp = binding.layoutActionDock.layoutParams
        val newDockW = if (landscapeLayout) sideWidth else targetW
        val newDockH = if (landscapeLayout) targetH else dockHeight
        if (dockLp.width != newDockW || dockLp.height != newDockH) {
            dockLp.width = newDockW
            dockLp.height = newDockH
            binding.layoutActionDock.layoutParams = dockLp
        }
    }

    private fun hasAllRequiredPermissions(): Boolean {
        val locGranted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val nearbyGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.NEARBY_WIFI_DEVICES
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        return locGranted && nearbyGranted && displayHelper.isShizukuReady()
    }

    private fun startBreathingLight() {
        if (breathingAnimator?.isRunning == true) return
        val sx = ObjectAnimator.ofFloat(binding.viewStatusHalo, View.SCALE_X, 0.85f, 1.45f).apply {
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            duration = 900L
        }
        val sy = ObjectAnimator.ofFloat(binding.viewStatusHalo, View.SCALE_Y, 0.85f, 1.45f).apply {
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            duration = 900L
        }
        val alpha = ObjectAnimator.ofFloat(binding.viewStatusHalo, View.ALPHA, 0.16f, 0.50f).apply {
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            duration = 900L
        }
        breathingAnimator = AnimatorSet().apply {
            playTogether(sx, sy, alpha)
            start()
        }
    }

    private fun stopBreathingLight() {
        breathingAnimator?.cancel()
        breathingAnimator = null
        binding.viewStatusHalo.scaleX = 1f
        binding.viewStatusHalo.scaleY = 1f
        binding.viewStatusHalo.alpha = 0.24f
    }

    private fun renderCastState(state: CastingForegroundService.CastState) {
        val isWorking = state == CastingForegroundService.CastState.CONNECTING ||
            state == CastingForegroundService.CastState.READY ||
            state == CastingForegroundService.CastState.STREAMING

        val dotColorRes: Int
        when (state) {
            CastingForegroundService.CastState.ERROR -> {
                dotColorRes = R.color.brand_red
                stopBreathingLight()
            }
            CastingForegroundService.CastState.CONNECTING,
            CastingForegroundService.CastState.READY,
            CastingForegroundService.CastState.STREAMING -> {
                dotColorRes = R.color.status_green
                startBreathingLight()
            }
            CastingForegroundService.CastState.IDLE -> {
                dotColorRes = if (hasAllRequiredPermissions()) {
                    R.color.status_green
                } else {
                    R.color.status_amber
                }
                stopBreathingLight()
            }
        }

        val dotColor = ContextCompat.getColor(this, dotColorRes)
        binding.viewStatusDot.backgroundTintList = ColorStateList.valueOf(dotColor)
        binding.viewStatusHalo.backgroundTintList = ColorStateList.valueOf(dotColor)

        val isPreConnectedPortrait =
            (state == CastingForegroundService.CastState.READY && castService?.isPortraitMode == true) ||
                (state == CastingForegroundService.CastState.STREAMING && castService?.isStandbyCasting == true)
        if (isWorking && !isPreConnectedPortrait) {
            if (state == CastingForegroundService.CastState.STREAMING) {
                binding.btnToggleCast.setText(R.string.action_stop_cast)
            } else if (castService?.isAutoReconnecting == true) {
                binding.btnToggleCast.text = "取消自动重连"
            } else {
                binding.btnToggleCast.text = "停止连接"
            }
            binding.btnToggleCast.setIconResource(R.drawable.ic_cast_stop)
            binding.btnToggleCast.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.brand_red)
            )
            binding.btnToggleCast.setTextColor(ContextCompat.getColor(this, R.color.white))
            binding.btnToggleCast.iconTint = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.white)
            )
        } else {
            if (isPreConnectedPortrait) {
                binding.btnToggleCast.text = "立即投屏（已预连）"
            } else {
                binding.btnToggleCast.setText(R.string.action_start_cast)
            }
            binding.btnToggleCast.setIconResource(R.drawable.ic_cast_play)
            binding.btnToggleCast.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.accent_cyan)
            )
            val white = ContextCompat.getColor(this, R.color.white)
            binding.btnToggleCast.setTextColor(white)
            binding.btnToggleCast.iconTint = ColorStateList.valueOf(white)
        }

        binding.ridingSceneBg.setRidingActive(isWorking)
        updatePlaceholderVisibility()
    }

    private fun showPortConflictDialog(port: Int, message: String) {
        val oemPkg = "com.sundirohonda.app"
        val hasOemApp = runCatching {
            packageManager.getPackageInfo(oemPkg, 0)
            true
        }.getOrDefault(false)

        val builder = MaterialAlertDialogBuilder(this)
            .setTitle("投屏端口 $port 被占用")
            .setMessage(
                "$message\n\n原因：原厂新大洲本田 App 会在后台常驻占用 10920–10922 端口，仅划掉后台任务可能无法释放，需要点一次「强行停止」。"
            )
            .setNegativeButton("知道了", null)

        if (hasOemApp) {
            builder.setPositiveButton("去强停原厂 App") { _, _ ->
                runCatching {
                    startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                            data = Uri.parse("package:$oemPkg")
                        }
                    )
                }.onFailure {
                    Toast.makeText(this, "无法打开原厂 App 详情页，请手动在系统设置中强行停止", Toast.LENGTH_LONG).show()
                }
            }
        }
        builder.show()
    }

    private fun applyLandscapeLayout(landscape: Boolean) {
        if (landscapeLayout == landscape) return
        landscapeLayout = landscape
        val stage = binding.previewStage
        val dock = binding.layoutActionDock
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).roundToInt()
        stage.orientation = if (landscape) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        stage.gravity = Gravity.CENTER
        dock.orientation = if (landscape) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        dock.gravity = Gravity.CENTER
        if (landscape) {
            originalDockBackground = dock.background
            originalOrientationTint = binding.btnToggleOrientation.backgroundTintList
        }
        dock.background = if (landscape) null else originalDockBackground
        dock.elevation = if (landscape) 0f else dp(6).toFloat()
        dock.setPadding(dp(if (landscape) 0 else 5), dp(if (landscape) 0 else 5),
            dp(if (landscape) 0 else 5), dp(if (landscape) 0 else 5))
        dock.layoutParams = LinearLayout.LayoutParams(if (landscape) dp(76) else -1, dp(54)).apply {
            gravity = Gravity.CENTER
            topMargin = if (landscape) 0 else dp(10)
            marginStart = if (landscape) dp(10) else 0
        }
        val buttons = listOf(binding.btnToggleCast, binding.btnToggleOrientation)
        buttons.forEachIndexed { index, button ->
            button.layoutParams = LinearLayout.LayoutParams(
                if (landscape) -1 else 0, if (landscape) 0 else -1,
                if (landscape || index == 1) 1f else 1.65f
            ).apply {
                if (index == 1) {
                    if (landscape) topMargin = dp(8) else marginStart = dp(4)
                }
            }
            button.iconGravity = if (landscape) MaterialButton.ICON_GRAVITY_TEXT_TOP else MaterialButton.ICON_GRAVITY_TEXT_START
            button.iconSize = dp(if (landscape) 24 else 16)
            button.iconPadding = dp(6)
            button.setPadding(dp(if (landscape) 2 else if (index == 0) 12 else 8), 0,
                dp(if (landscape) 2 else if (index == 0) 12 else 8), 0)
            button.textSize = if (landscape) 12f else 14f
            button.elevation = if (landscape) dp(4).toFloat() else 0f
        }
        binding.btnToggleOrientation.backgroundTintList = if (landscape)
            ColorStateList.valueOf(ContextCompat.getColor(this, R.color.white)) else originalOrientationTint
        (binding.layoutPreviewPlaceholder.getChildAt(2) as TextView).text = if (landscape)
            "点击右侧「开始投屏」即可连接仪表开始导航" else getString(R.string.preview_placeholder_desc)
    }

    private fun setPhoneOrientation(portrait: Boolean) {
        phonePortrait = portrait
        val svc = castService
        svc?.setPhonePortraitPreview(portrait)
        renderOrientation(portrait)
        if (svc != null && !svc.isUserCasting && svc.castState == CastingForegroundService.CastState.IDLE) svc.setOrientation(portrait)
        binding.previewStage.post {
            if (svc != null) updatePreviewAspectRatio(svc.currentWidth, svc.currentHeight, animate = false)
        }
    }

    private fun renderOrientation(isPortrait: Boolean) {
        binding.btnToggleOrientation.text = if (isPortrait) "横屏" else "退出全屏"
        val orientation = if (isPortrait) ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        if (requestedOrientation != orientation) requestedOrientation = orientation
        val content = binding.previewStage.parent as android.widget.LinearLayout
        content.getChildAt(0).visibility = if (isPortrait) View.VISIBLE else View.GONE
        applyLandscapeLayout(!isPortrait)
        binding.ridingSceneBg.visibility = View.VISIBLE
        val dp = resources.displayMetrics.density
        val h = ((if (isPortrait) 16 else 8) * dp).roundToInt()
        val v = ((if (isPortrait) 10 else 4) * dp).roundToInt()
        content.setPadding(h, v, h, if (isPortrait) (12 * dp).roundToInt() else v)
        binding.previewStage.setPadding(0, (4 * dp).roundToInt(), 0, (4 * dp).roundToInt())
        WindowCompat.setDecorFitsSystemWindows(window, isPortrait)
        content.fitsSystemWindows = isPortrait
        val controller = WindowInsetsControllerCompat(window, binding.root)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (isPortrait) controller.show(WindowInsetsCompat.Type.systemBars())
        else controller.hide(WindowInsetsCompat.Type.systemBars())
        binding.previewStage.requestLayout()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("phonePortrait", phonePortrait)
        super.onSaveInstanceState(outState)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val svc = castService ?: return
        renderOrientation(phonePortrait)
        binding.previewStage.post {
            updatePreviewAspectRatio(svc.currentWidth, svc.currentHeight, animate = false)
        }
    }

    @Deprecated("Deprecated in Android")
    override fun onBackPressed() {
        if (!phonePortrait) {
            setPhoneOrientation(true)
        } else {
            super.onBackPressed()
        }
    }

    private fun updatePlaceholderVisibility() {
        val active = castService?.isVirtualDisplayActive == true
        binding.layoutPreviewPlaceholder.visibility = if (active) View.GONE else View.VISIBLE
    }

    private fun launchWifiQrScanner() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            cameraPermLauncher.launch(Manifest.permission.CAMERA)
            return
        }
        qrScanLauncher.launch(
            QrScanActivity.createIntent(
                this,
                "请对准仪表 Wi-Fi 二维码，扫完即自动保存并连接"
            )
        )
    }

    private fun showScanRequiredDialog() {
        MaterialAlertDialogBuilder(this)
            .setTitle("请先扫码绑定车机")
            .setMessage("当前尚未保存车机 Wi-Fi 信息。\n\n请先打开仪表投屏/连接界面，扫描屏幕上的二维码，扫码后将自动保存并开始投屏。")
            .setPositiveButton("去扫码连接") { _, _ ->
                launchWifiQrScanner()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun handleScannedWifiAndConnect(raw: String) {
        val parsed = WifiQrParser.parse(raw)
        if (parsed == null) {
            castService?.appendExternalLog("首页扫码未能识别 Wi-Fi 信息，原始内容: $raw")
            MaterialAlertDialogBuilder(this)
                .setTitle("未识别到 Wi-Fi 信息")
                .setMessage("扫描到的内容：\n$raw\n\n未匹配到标准 Wi-Fi / 车机热点格式。")
                .setPositiveButton("复制内容") { _, _ ->
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("Scanned QR", raw))
                    Toast.makeText(this, "已复制扫码内容", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("关闭", null)
                .show()
            return
        }

        // Persist as the new default dashboard Wi-Fi config for future launches
        prefs.ssid = parsed.ssid
        parsed.passphrase?.let { prefs.passphrase = it }
        parsed.dashboardIp?.let { prefs.dashboardIp = it }

        val svc = castService
        val summary = buildString {
            append("SSID=").append(prefs.ssid)
            if (parsed.passphrase != null) append(", 密码已更新")
            if (parsed.dashboardIp != null) append(", IP=").append(prefs.dashboardIp)
        }
        svc?.appendExternalLog("首页扫码已覆盖默认 Wi-Fi 配置并触发连接: $summary")
        Toast.makeText(this, "已保存并连接：${prefs.ssid}", Toast.LENGTH_LONG).show()

        if (svc != null) {
            if (svc.castState == CastingForegroundService.CastState.CONNECTING ||
                svc.castState == CastingForegroundService.CastState.READY ||
                svc.castState == CastingForegroundService.CastState.STREAMING
            ) {
                svc.stopCasting()
            }
            svc.startCasting(prefs.dashboardIp, prefs.ssid, prefs.passphrase)
            if (!svc.isVirtualDisplayActive && svc.isShizukuReady()) {
                svc.launchAmapOnVirtualDisplay()
            }
        }
    }

    private fun requestNeededPermissions() {
        val perms = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms += Manifest.permission.BLUETOOTH_SCAN
            perms += Manifest.permission.BLUETOOTH_CONNECT
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms += Manifest.permission.NEARBY_WIFI_DEVICES
            perms += Manifest.permission.POST_NOTIFICATIONS
        }
        permLauncher.launch(perms.toTypedArray())
    }

    override fun onDestroy() {
        stopBreathingLight()
        runCatching { Shizuku.removeRequestPermissionResultListener(shizukuPermListener) }
        val svc = castService
        val shouldStopIdleService = isFinishing && (
            svc == null ||
                svc.castState == CastingForegroundService.CastState.IDLE ||
                svc.castState == CastingForegroundService.CastState.ERROR
            )
        svc?.apply {
            setPreviewSurface(null)
            stateListener = null
            errorListener = null
            bindConflictListener = null
            displaySizeListener = null
            if (shouldStopIdleService) {
                shutdownAndStopSelf()
            }
        }
        runCatching { unbindService(serviceConn) }
        if (shouldStopIdleService) {
            runCatching { stopService(Intent(this, CastingForegroundService::class.java)) }
        }
        super.onDestroy()
    }
}
