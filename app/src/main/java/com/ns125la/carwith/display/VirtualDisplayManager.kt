package com.ns125la.carwith.display

import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Build
import android.os.IBinder
import android.util.Log
import android.view.InputDevice
import android.view.InputEvent
import android.view.MotionEvent
import android.view.Surface
import org.lsposed.hiddenapibypass.HiddenApiBypass
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper
import java.lang.reflect.Method
import java.util.concurrent.Executors

/**
 * Creates and dynamically resizes a VirtualDisplay backed by the MediaCodec input Surface,
 * and launches Amap directly onto that display ID via Shizuku / ActivityOptions.
 */
class VirtualDisplayManager(private val context: Context) {

    var onLog: ((String) -> Unit)? = null

    private var virtualDisplay: VirtualDisplay? = null
    private var shizukuDisplayManager: Any? = null
    private var shizukuDisplayCallback: Any? = null
    private var shizukuDisplayId: Int = -1
    private val inputExecutor = Executors.newSingleThreadExecutor()
    private var cachedInputManager: Any? = null
    private var cachedInjectMethod: Method? = null
    private var cachedSetDisplayIdMethod: Method? = null
    private var directInputUnavailable = false
    private var cachedPowerManager: Any? = null
    private var cachedUserActivityMethod: Method? = null
    private var powerKeepAliveUnavailable = false

    val displayId: Int
        get() = if (shizukuDisplayId > 0) shizukuDisplayId else (virtualDisplay?.display?.displayId ?: -1)

    fun createDisplay(width: Int, height: Int, dpi: Int = 160, surface: Surface): Int {
        release(blocking = true)

        // Prefer creating an ALWAYS_UNLOCKED + OWN_DISPLAY_GROUP + TRUSTED VirtualDisplay
        // via Shizuku's IDisplayManager so locking the phone screen never pauses Amap.
        if (isShizukuReady() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val privId = createPrivilegedDisplayViaShizuku(width, height, dpi, surface)
            if (privId > 0) {
                applyOrientationLockAsync(privId)
                return privId
            }
        }

        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val baseFlags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
            DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION or
            DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
        // Request WMS to destroy virtual display content on removal/process death so Amap
        // never gets reparented onto the phone's main screen if the app is killed or uninstalled.
        virtualDisplay = try {
            dm.createVirtualDisplay(
                "NS125LA-CastDisplay",
                width,
                height,
                dpi,
                surface,
                baseFlags or VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL
            )
        } catch (_: SecurityException) {
            dm.createVirtualDisplay(
                "NS125LA-CastDisplay",
                width,
                height,
                dpi,
                surface,
                baseFlags
            )
        }
        val id = displayId
        onLog?.invoke("已创建普通虚拟屏 id=$id（应用进程，无 NEVER_BLANK）")
        if (id > 0 && isShizukuReady()) {
            applyOrientationLockAsync(id)
            logActualDisplayFlags(id)
        }
        return id
    }

    /**
     * Resizes the existing VirtualDisplay in-place and swaps its Surface without destroying
     * the displayId, allowing Amap to smoothly switch between landscape and portrait layouts
     * while preserving navigation/search state.
     */
    fun resizeOrCreateDisplay(width: Int, height: Int, dpi: Int = 160, surface: Surface): Int {
        if (shizukuDisplayId > 0 && shizukuDisplayManager != null && shizukuDisplayCallback != null) {
            val ok = resizePrivilegedDisplayViaShizuku(width, height, dpi, surface)
            if (ok) {
                if (isShizukuReady()) {
                    applyOrientationLockAsync(shizukuDisplayId)
                }
                return shizukuDisplayId
            }
        }
        val existing = virtualDisplay
        if (existing != null && displayId > 0) {
            existing.setSurface(surface)
            existing.resize(width, height, dpi)
            if (isShizukuReady()) {
                applyOrientationLockAsync(displayId)
            }
            return displayId
        }
        return createDisplay(width, height, dpi, surface)
    }

    private fun createPrivilegedDisplayViaShizuku(
        width: Int,
        height: Int,
        dpi: Int,
        surface: Surface
    ): Int {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                runCatching { HiddenApiBypass.addHiddenApiExemptions("") }
            }
            val smClass = Class.forName("android.os.ServiceManager")
            val getService = smClass.getMethod("getService", String::class.java)
            val rawBinder = getService.invoke(null, "display") as? IBinder ?: return -1
            val wrapped = ShizukuBinderWrapper(rawBinder)
            val stubClass = Class.forName("android.hardware.display.IDisplayManager\$Stub")
            val asInterface = stubClass.getMethod("asInterface", IBinder::class.java)
            val idm = asInterface.invoke(null, wrapped) ?: return -1

            // Build VirtualDisplayConfig without VIRTUAL_DISPLAY_FLAG_PUBLIC so AOSP
            // VirtualDisplayAdapter sets FLAG_PRIVATE | FLAG_NEVER_BLANK. Even if an OEM ROM
            // (e.g. Honor MagicOS) ignores FLAG_OWN_DISPLAY_GROUP and forces the display into
            // DisplayGroup 0, FLAG_NEVER_BLANK prevents DisplayManagerService.requestPowerState()
            // from pushing the virtual display into DOZE/OFF when the phone screen turns off.
            val basePrivateFlags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION or
                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
                VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL
            // TRUSTED / OWN_DISPLAY_GROUP / ALWAYS_UNLOCKED need privileged permissions.
            // HarmonyOS shell often lacks ADD_TRUSTED_DISPLAY, so those attempts are retried
            // without them. Omitting PUBLIC still lets the system mark the display private
            // and attach FLAG_NEVER_BLANK.
            val trustedPrivateFlags = basePrivateFlags or
                VIRTUAL_DISPLAY_FLAG_TRUSTED or
                VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP or
                VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED
            // Without OWN_DISPLAY_GROUP (and without displayGroupName), AOSP / MagicOS attaches
            // FLAG_NEVER_BLANK to private virtual displays instead of relying on an independent
            // DisplayGroup (which Honor MagicOS 11 forces back into Group 0).
            val trustedNoGroupFlags = basePrivateFlags or
                VIRTUAL_DISPLAY_FLAG_TRUSTED or
                VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED
            val untrustedGroupFlags = basePrivateFlags or
                VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP or
                VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED
            val publicFallbackFlags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or trustedPrivateFlags

            val createMethod = idm.javaClass.methods.firstOrNull { m ->
                m.name == "createVirtualDisplay" &&
                    m.parameterTypes.isNotEmpty() &&
                    m.parameterTypes[0].name == "android.hardware.display.VirtualDisplayConfig"
            } ?: return -1

            val cbInterface = Class.forName("android.hardware.display.IVirtualDisplayCallback")
            val cbStubClass = Class.forName("android.hardware.display.IVirtualDisplayCallback\$Stub")

            fun newCallback(): Any {
                return createVirtualDisplayCallbackBinder()
                    ?: java.lang.reflect.Proxy.newProxyInstance(
                        cbStubClass.classLoader,
                        arrayOf(cbInterface)
                    ) { _, method, _ ->
                        when (method.name) {
                            "asBinder" -> android.os.Binder()
                            "toString" -> "NS125LA-VirtualDisplayCallback"
                            "hashCode" -> 0
                            "equals" -> false
                            else -> null
                        }
                    }
            }

            fun releaseQuietly(cb: Any) {
                runCatching {
                    val rel = idm.javaClass.getMethod("releaseVirtualDisplay", cbInterface)
                    rel.invoke(idm, cb)
                }
            }

            fun invokeCreate(flags: Int, useGroupName: Boolean): Pair<Int, Any> {
                val cb = newCallback()
                val builderClass = Class.forName("android.hardware.display.VirtualDisplayConfig\$Builder")
                val builderCtor = builderClass.getConstructor(
                    String::class.java,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType
                )
                val builder = builderCtor.newInstance("NS125LA-CastDisplay", width, height, dpi)
                builderClass.getMethod("setFlags", Int::class.javaPrimitiveType).invoke(builder, flags)
                builderClass.getMethod("setSurface", Surface::class.java).invoke(builder, surface)
                if (useGroupName) {
                    // Also set an explicit displayGroupName when requesting OWN_DISPLAY_GROUP
                    // as a second hint for LogicalDisplayMapper to assign a dedicated DisplayGroup.
                    runCatching {
                        builderClass.getMethod("setDisplayGroupName", String::class.java)
                            .invoke(builder, "NS125LA-CastGroup")
                    }
                }
                val config = builderClass.getMethod("build").invoke(builder)

                val args = Array<Any?>(createMethod.parameterTypes.size) { idx ->
                    val pt = createMethod.parameterTypes[idx]
                    when {
                        pt.name == "android.hardware.display.VirtualDisplayConfig" -> config
                        pt.name == "android.hardware.display.IVirtualDisplayCallback" -> cb
                        pt == String::class.java -> "com.android.shell"
                        pt == Int::class.javaPrimitiveType -> -1
                        else -> null
                    }
                }
                val createdId = (createMethod.invoke(idm, *args) as? Int) ?: -1
                return createdId to cb
            }

            data class DisplayAttempt(val flags: Int, val useGroupName: Boolean, val tag: String)

            val attempts = listOf(
                DisplayAttempt(trustedPrivateFlags, true, "NEVER_BLANK+ALWAYS_UNLOCKED"),
                DisplayAttempt(trustedNoGroupFlags, false, "NEVER_BLANK+TRUSTED_NO_GROUP"),
                DisplayAttempt(basePrivateFlags, false, "NEVER_BLANK+PRIVATE"),
                DisplayAttempt(untrustedGroupFlags, true, "NEVER_BLANK+UNTRUSTED"),
                DisplayAttempt(publicFallbackFlags, true, "PUBLIC+ALWAYS_UNLOCKED")
            )
            var chosenId = -1
            var chosenCallback: Any? = null
            var modeTag = ""
            var unsafeFallback: DisplayAttempt? = null

            for ((index, attempt) in attempts.withIndex()) {
                val created = runCatching { invokeCreate(attempt.flags, attempt.useGroupName) }.getOrElse { t ->
                    val cause = t.cause ?: t
                    Log.w("VirtualDisplay", "VirtualDisplay attempt ${attempt.tag} failed", cause)
                    onLog?.invoke(
                        "虚拟屏创建失败 (${attempt.tag}): ${cause.javaClass.simpleName}: ${cause.message}"
                    )
                    -1 to null
                }
                val createdId = created.first
                val createdCb = created.second
                if (createdId <= 0 || createdCb == null) {
                    if (index < attempts.lastIndex) {
                        onLog?.invoke("改为尝试 ${attempts[index + 1].tag}")
                    }
                    continue
                }

                val inspected = inspectDisplayFlags(createdId, attempt.tag)
                if (inspected == null || inspected.isScreenOffSafe) {
                    chosenId = createdId
                    chosenCallback = createdCb
                    modeTag = attempt.tag
                    break
                }

                // Confirmed unsafe for screen-off: forced into main Group 0 without FLAG_NEVER_BLANK.
                if (unsafeFallback == null) {
                    unsafeFallback = attempt
                }
                onLog?.invoke(
                    "虚拟屏 (${attempt.tag}, id=$createdId) 落入主屏 Group 0 且无 NEVER_BLANK，息屏会被连带 DOZE，释放并尝试下一方案"
                )
                releaseQuietly(createdCb)
                if (index < attempts.lastIndex) {
                    onLog?.invoke("改为尝试 ${attempts[index + 1].tag}")
                }
            }

            if (chosenId <= 0 && unsafeFallback != null) {
                onLog?.invoke("所有候选标志均未获得 NEVER_BLANK 或独立 DisplayGroup，回退使用 ${unsafeFallback.tag}")
                val fallbackResult = runCatching {
                    invokeCreate(unsafeFallback.flags, unsafeFallback.useGroupName)
                }.getOrNull()
                if (fallbackResult != null && fallbackResult.first > 0) {
                    chosenId = fallbackResult.first
                    chosenCallback = fallbackResult.second
                    modeTag = unsafeFallback.tag
                    inspectDisplayFlags(chosenId, "$modeTag/fallback")
                }
            }

            if (chosenId > 0 && chosenCallback != null) {
                shizukuDisplayManager = idm
                shizukuDisplayCallback = chosenCallback
                shizukuDisplayId = chosenId
                Log.i("VirtualDisplay", "Created privileged VirtualDisplay id=$chosenId ($modeTag)")
                onLog?.invoke("已通过 Shizuku 创建特权虚拟屏 (id=$chosenId, $modeTag)")
            } else {
                onLog?.invoke("Shizuku 特权虚拟屏返回无效 id=$chosenId，将降级为普通虚拟屏")
            }
            chosenId
        } catch (t: Throwable) {
            val cause = t.cause ?: t
            Log.w("VirtualDisplay", "createPrivilegedDisplayViaShizuku failed, falling back", t)
            onLog?.invoke("Shizuku 特权虚拟屏创建失败，降级为普通虚拟屏: ${cause.javaClass.simpleName}: ${cause.message}")
            -1
        }
    }

    /**
     * Refreshes userActivity exclusively on the VirtualDisplay's own DisplayGroup via Shizuku
     * IPowerManager so OEM ROMs (e.g. Honor MagicOS) never auto-sleep the VirtualDisplay after
     * the phone's 30s/60s screen timeout, while letting the phone's main screen sleep normally.
     */
    fun keepVirtualDisplayAwake() {
        val id = displayId
        if (id <= 0 || !isShizukuReady() || powerKeepAliveUnavailable) return
        try {
            if (cachedPowerManager == null || cachedUserActivityMethod == null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    runCatching { HiddenApiBypass.addHiddenApiExemptions("") }
                }
                val smClass = Class.forName("android.os.ServiceManager")
                val getService = smClass.getMethod("getService", String::class.java)
                val rawBinder = getService.invoke(null, "power") as? IBinder ?: return
                val wrapped = ShizukuBinderWrapper(rawBinder)
                val stubClass = Class.forName("android.os.IPowerManager\$Stub")
                val asInterface = stubClass.getMethod("asInterface", IBinder::class.java)
                val pm = asInterface.invoke(null, wrapped) ?: return

                // Only use the 4-arg display-scoped overload: userActivity(int displayId, long time, int event, int flags)
                // so we never wake up the phone's main display.
                val method = pm.javaClass.methods.firstOrNull { m ->
                    m.name == "userActivity" &&
                        m.parameterTypes.size == 4 &&
                        m.parameterTypes[0] == Int::class.javaPrimitiveType &&
                        m.parameterTypes[1] == Long::class.javaPrimitiveType &&
                        m.parameterTypes[2] == Int::class.javaPrimitiveType &&
                        m.parameterTypes[3] == Int::class.javaPrimitiveType
                }
                if (method == null) {
                    powerKeepAliveUnavailable = true
                    return
                }
                cachedPowerManager = pm
                cachedUserActivityMethod = method
            }
            // USER_ACTIVITY_EVENT_OTHER = 0, USER_ACTIVITY_FLAG_NO_CHANGE_LIGHTS = 1
            cachedUserActivityMethod?.invoke(
                cachedPowerManager,
                id,
                android.os.SystemClock.uptimeMillis(),
                0,
                1
            )
        } catch (t: Throwable) {
            Log.w("VirtualDisplay", "keepVirtualDisplayAwake failed", t)
            powerKeepAliveUnavailable = true
        }
    }

    private fun createVirtualDisplayCallbackBinder(): Any? {
        return try {
            val cbInterface = Class.forName("android.hardware.display.IVirtualDisplayCallback")
            val descriptor = "android.hardware.display.IVirtualDisplayCallback"
            val binder = object : android.os.Binder() {
                override fun onTransact(
                    code: Int,
                    data: android.os.Parcel,
                    reply: android.os.Parcel?,
                    flags: Int
                ): Boolean {
                    if (code == INTERFACE_TRANSACTION) {
                        reply?.writeString(descriptor)
                        return true
                    }
                    return true
                }
            }
            // Wrap our local Binder as IVirtualDisplayCallback proxy
            java.lang.reflect.Proxy.newProxyInstance(
                cbInterface.classLoader,
                arrayOf(cbInterface)
            ) { _, method, _ ->
                when (method.name) {
                    "asBinder" -> binder
                    "toString" -> "NS125LA-VDCB"
                    "hashCode" -> binder.hashCode()
                    "equals" -> false
                    else -> null
                }
            }
        } catch (t: Throwable) {
            Log.w("VirtualDisplay", "createVirtualDisplayCallbackBinder failed", t)
            null
        }
    }

    private fun resizePrivilegedDisplayViaShizuku(
        width: Int,
        height: Int,
        dpi: Int,
        surface: Surface
    ): Boolean {
        val idm = shizukuDisplayManager ?: return false
        val cb = shizukuDisplayCallback ?: return false
        return try {
            val cbInterface = Class.forName("android.hardware.display.IVirtualDisplayCallback")
            val setSurface = idm.javaClass.getMethod("setVirtualDisplaySurface", cbInterface, Surface::class.java)
            setSurface.invoke(idm, cb, surface)
            val resize = idm.javaClass.getMethod(
                "resizeVirtualDisplay",
                cbInterface,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType
            )
            resize.invoke(idm, cb, width, height, dpi)
            true
        } catch (t: Throwable) {
            Log.w("VirtualDisplay", "resizePrivilegedDisplayViaShizuku failed", t)
            false
        }
    }

    private fun applyOrientationLockAsync(targetDisplayId: Int) {
        Thread {
            val ignore = runShizukuCmd(arrayOf("wm", "set-ignore-orientation-request", "-d", targetDisplayId.toString(), "true"))
            val fixed = runShizukuCmd(arrayOf("wm", "fixed-to-user-rotation", "-d", targetDisplayId.toString(), "enabled"))
            val rotation = runShizukuCmd(arrayOf("wm", "user-rotation", "-d", targetDisplayId.toString(), "lock", "0"))
            onLog?.invoke("虚拟屏方向设置 id=$targetDisplayId: ignore=$ignore fixed=$fixed rotation=$rotation")
            setDisplayImePolicy(targetDisplayId, 1) // DISPLAY_IME_POLICY_FALLBACK_DISPLAY
        }.start()
    }

    private fun setDisplayImePolicy(targetDisplayId: Int, policy: Int) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                runCatching { HiddenApiBypass.addHiddenApiExemptions("") }
            }
            val smClass = Class.forName("android.os.ServiceManager")
            val getService = smClass.getMethod("getService", String::class.java)
            val rawBinder = getService.invoke(null, "window") as? IBinder ?: return
            val wrapped = ShizukuBinderWrapper(rawBinder)
            val stubClass = Class.forName("android.view.IWindowManager\$Stub")
            val asInterface = stubClass.getMethod("asInterface", IBinder::class.java)
            val wm = asInterface.invoke(null, wrapped) ?: return
            val method = wm.javaClass.getMethod(
                "setDisplayImePolicy",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType
            )
            method.invoke(wm, targetDisplayId, policy)
        } catch (t: Throwable) {
            Log.w("VirtualDisplay", "setDisplayImePolicy failed", t)
        }
    }

    /**
     * Injects a real-time multi-touch MotionEvent (supports pinch-to-zoom, two-finger rotate/tilt,
     * smooth dragging, and long-press) directly into the VirtualDisplay via Shizuku IInputManager.
     * Returns false if direct injection is unavailable so caller can fall back to shell input.
     */
    fun injectMotionEvent(
        sourceEvent: MotionEvent,
        viewWidth: Float,
        viewHeight: Float,
        displayWidth: Int,
        displayHeight: Int
    ): Boolean {
        val id = displayId
        if (id <= 0 || !isShizukuReady() || directInputUnavailable) return false
        if (!ensureDirectInputReady()) return false
        if (viewWidth <= 0f || viewHeight <= 0f || displayWidth <= 0 || displayHeight <= 0) return false

        val pointerCount = sourceEvent.pointerCount
        if (pointerCount <= 0) return false

        val props = Array(pointerCount) { i ->
            MotionEvent.PointerProperties().also { sourceEvent.getPointerProperties(i, it) }
        }
        val coords = Array(pointerCount) { i ->
            MotionEvent.PointerCoords().also {
                sourceEvent.getPointerCoords(i, it)
                it.x = ((it.x / viewWidth) * displayWidth).coerceIn(0f, displayWidth.toFloat())
                it.y = ((it.y / viewHeight) * displayHeight).coerceIn(0f, displayHeight.toFloat())
                if (it.pressure <= 0f) it.pressure = 1f
                if (it.size <= 0f) it.size = 1f
            }
        }

        val mapped = MotionEvent.obtain(
            sourceEvent.downTime,
            sourceEvent.eventTime,
            sourceEvent.action,
            pointerCount,
            props,
            coords,
            sourceEvent.metaState,
            sourceEvent.buttonState,
            1f,
            1f,
            0,
            0,
            InputDevice.SOURCE_TOUCHSCREEN,
            0
        )

        val isSingleFingerUp = sourceEvent.actionMasked == MotionEvent.ACTION_UP && pointerCount == 1
        inputExecutor.execute {
            try {
                if (isSingleFingerUp) {
                    // Wait briefly so the main display finishes its own ACTION_UP focus cycle;
                    // otherwise InputMethodManager rejects re-opening the IME on the virtual display.
                    Thread.sleep(45)
                }
                cachedSetDisplayIdMethod?.invoke(mapped, id)
                cachedInjectMethod?.invoke(cachedInputManager, mapped, 0)
            } catch (t: Throwable) {
                Log.w("VirtualDisplay", "Direct injectInputEvent failed", t)
                directInputUnavailable = true
            } finally {
                runCatching { mapped.recycle() }
            }
        }
        return true
    }

    private fun ensureDirectInputReady(): Boolean {
        if (cachedInputManager != null && cachedInjectMethod != null && cachedSetDisplayIdMethod != null) {
            return true
        }
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                runCatching { HiddenApiBypass.addHiddenApiExemptions("") }
            }
            val smClass = Class.forName("android.os.ServiceManager")
            val getService = smClass.getMethod("getService", String::class.java)
            val rawBinder = getService.invoke(null, "input") as? IBinder ?: return false
            val wrapped = ShizukuBinderWrapper(rawBinder)
            val stubClass = Class.forName("android.hardware.input.IInputManager\$Stub")
            val asInterface = stubClass.getMethod("asInterface", IBinder::class.java)
            val im = asInterface.invoke(null, wrapped) ?: return false
            val injectMethod = im.javaClass.getMethod(
                "injectInputEvent",
                InputEvent::class.java,
                Int::class.javaPrimitiveType
            )
            val setDisplayId = MotionEvent::class.java.getMethod(
                "setDisplayId",
                Int::class.javaPrimitiveType
            )
            cachedInputManager = im
            cachedInjectMethod = injectMethod
            cachedSetDisplayIdMethod = setDisplayId
            true
        } catch (t: Throwable) {
            Log.w("VirtualDisplay", "ensureDirectInputReady failed", t)
            directInputUnavailable = true
            false
        }
    }

    fun injectTap(x: Float, y: Float) {
        val id = displayId
        if (id <= 0 || !isShizukuReady()) return
        runShizukuCmd(arrayOf("input", "-d", id.toString(), "tap", x.toInt().toString(), y.toInt().toString()))
    }

    fun injectSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Int = 180) {
        val id = displayId
        if (id <= 0 || !isShizukuReady()) return
        runShizukuCmd(
            arrayOf(
                "input", "-d", id.toString(), "swipe",
                x1.toInt().toString(), y1.toInt().toString(),
                x2.toInt().toString(), y2.toInt().toString(),
                durationMs.toString()
            )
        )
    }

    fun injectBackKey() {
        val id = displayId
        if (id <= 0 || !isShizukuReady()) return
        runShizukuCmd(arrayOf("input", "-d", id.toString(), "keyevent", "4"))
    }

    data class ScreenOffDiagResult(
        val passed: Boolean,
        val summary: String,
        val fullReport: String
    )

    /**
     * Runs an automated bright -> screen-off (4s) -> wake diagnostic via Shizuku shell to verify
     * whether the VirtualDisplay stays ON (via FLAG_NEVER_BLANK / own DisplayGroup) and keeps Amap
     * alive when the phone screen is turned off.
     */
    fun runScreenOffDiagnostic(): ScreenOffDiagResult {
        val targetId = displayId
        if (!isShizukuReady()) {
            return ScreenOffDiagResult(
                passed = false,
                summary = "Shizuku 未就绪，无法执行息屏诊断。",
                fullReport = "ERROR: Shizuku not ready"
            )
        }
        if (targetId <= 0) {
            return ScreenOffDiagResult(
                passed = false,
                summary = "虚拟屏尚未创建，请先启动虚拟屏后重试。",
                fullReport = "ERROR: VirtualDisplay not active (displayId=$targetId)"
            )
        }

        val script = """
            echo "=== 0. BRIGHT DISPLAY ==="
            dumpsys display | grep -E 'DisplayDeviceInfo\{"NS125LA-CastDisplay"|mDisplayId=0$|mDisplayId=$targetId$|mDisplayGroupId=|mFlags=|displayId $targetId,' | grep -v 'BrightnessEvent' | head -n 45
            echo "=== 0.5 DISPLAY GROUPS ==="
            dumpsys display | grep -A 8 'Display Groups:' | head -n 16
            input keyevent 223
            sleep 4
            echo "=== 1. DIM DISPLAY ==="
            dumpsys display | grep -E 'DisplayDeviceInfo\{"NS125LA-CastDisplay"|DisplayDeviceInfo\{"内置屏幕"|mDisplayId=0$|mDisplayId=$targetId$|mDisplayGroupId=|mState=' | grep -v 'BrightnessEvent' | head -n 40
            echo "=== 2. POWER ==="
            dumpsys power | grep -iE 'mWakefulness|powerGroupId|Power Group' | head -n 20
            echo "=== 3. SF ==="
            dumpsys SurfaceFlinger | grep -iE -A 4 'NS125LA-CastDisplay|LayerStack=$targetId$' | head -n 30
            echo "=== 4. WINDOWS ==="
            dumpsys window windows | grep -iE -B 1 -A 2 'mDisplayId=$targetId |displayId=$targetId,' | head -n 30
            input keyevent 224
        """.trimIndent()

        val rawOutput = runShizukuCmdWithOutput(arrayOf("sh", "-c", script))

        val brightSection = rawOutput.substringAfter("=== 0. BRIGHT DISPLAY ===", "")
            .substringBefore("=== 0.5 DISPLAY GROUPS ===")
        val dimSection = rawOutput.substringAfter("=== 1. DIM DISPLAY ===", "")
            .substringBefore("=== 2. POWER ===")
        val sfSection = rawOutput.substringAfter("=== 3. SF ===", "")
            .substringBefore("=== 4. WINDOWS ===")
        val winSection = rawOutput.substringAfter("=== 4. WINDOWS ===", "")

        val brightVdLine = brightSection.lines().firstOrNull { it.contains("DisplayDeviceInfo") && it.contains("NS125LA-CastDisplay") }.orEmpty()
        val dimVdLine = dimSection.lines().firstOrNull { it.contains("DisplayDeviceInfo") && it.contains("NS125LA-CastDisplay") }.orEmpty()

        val hasNeverBlank = brightVdLine.contains("FLAG_NEVER_BLANK")
        val hasPrivate = brightVdLine.contains("FLAG_PRIVATE")
        val hasOwnGroupFlag = brightVdLine.contains("FLAG_OWN_DISPLAY_GROUP")
        val hasAlwaysUnlocked = brightVdLine.contains("FLAG_ALWAYS_UNLOCKED")

        val brightGroupId = Regex("displayId\\s+$targetId,\\s*displayGroupId\\s+(\\d+)")
            .find(brightSection)?.groupValues?.getOrNull(1)
            ?: Regex("mDisplayId=$targetId\\s*\\n\\s*mDisplayGroupId=(\\d+)")
                .find(brightSection)?.groupValues?.getOrNull(1)
            ?: "未知"

        val dimVdState = Regex("state\\s+([A-Z_]+)").find(dimVdLine)?.groupValues?.getOrNull(1) ?: "未知"
        val sfPowerMode = Regex("powerMode=([A-Za-z_]+)").find(sfSection)?.groupValues?.getOrNull(1) ?: "未知"
        val hasAmapWin = winSection.contains("com.autonavi.minimap")
        val amapZeroAlpha = winSection.contains("alpha=0.0") && !winSection.contains("NewMapActivity")

        val passed = dimVdState == "ON" && !sfPowerMode.equals("Doze", ignoreCase = true) &&
            !sfPowerMode.equals("Off", ignoreCase = true)

        val deviceInfo = describeDevice()
        val verdict = if (passed) {
            "✅ 通过：息屏 4 秒后虚拟屏保持 ON（未进入 DOZE）"
        } else {
            "❌ 异常：息屏后虚拟屏状态=$dimVdState, SF powerMode=$sfPowerMode"
        }

        val summary = buildString {
            appendLine(verdict)
            appendLine("机型：$deviceInfo")
            appendLine("虚拟屏 ID：$targetId  |  DisplayGroupId：$brightGroupId")
            appendLine("关键标志：NEVER_BLANK=${if (hasNeverBlank) "有" else "无"} / PRIVATE=${if (hasPrivate) "有" else "无"} / OWN_GROUP=${if (hasOwnGroupFlag) "有" else "无"} / ALWAYS_UNLOCKED=${if (hasAlwaysUnlocked) "有" else "无"}")
            appendLine("息屏后虚拟屏 state：$dimVdState  |  SF powerMode：$sfPowerMode")
            append("息屏后高德窗口：${if (hasAmapWin) (if (amapZeroAlpha) "仅见隐藏窗口(alpha=0)" else "存活") else "未检测到"}")
        }

        val fullReport = buildString {
            appendLine("========== NS125LA 息屏投屏诊断报告 ==========")
            appendLine(summary)
            appendLine()
            appendLine("---------- 原始系统快照 ----------")
            appendLine(rawOutput.ifBlank { "(Shizuku 命令无输出)" })
            appendLine("==============================================")
        }

        onLog?.invoke("息屏诊断完成: $verdict (id=$targetId, group=$brightGroupId, NEVER_BLANK=$hasNeverBlank, dimState=$dimVdState, sf=$sfPowerMode)")
        return ScreenOffDiagResult(passed = passed, summary = summary, fullReport = fullReport)
    }

    private fun logActualDisplayFlags(id: Int) {
        inspectDisplayFlags(id, "NORMAL")
    }

    private fun inspectDisplayFlags(id: Int, modeTag: String): ActualDisplayFlags? {
        if (id <= 0 || !isShizukuReady()) return null
        val raw = runShizukuCmdWithOutput(
            arrayOf(
                "sh", "-c",
                "dumpsys display | grep -E 'NS125LA-CastDisplay|mDisplayId=$id\$|mDisplayGroupId=' | grep -v BrightnessEvent | head -n 40"
            )
        )
        val parsed = parseActualDisplayFlags(id, raw)
        if (parsed == null) {
            onLog?.invoke("虚拟屏实际标志 ($modeTag, id=$id)：dumpsys 未找到该屏")
            return null
        }
        fun yn(v: Boolean) = if (v) "有" else "无"
        val groupLabel = parsed.groupId?.toString() ?: "未知"
        onLog?.invoke(
            "虚拟屏实际标志 ($modeTag, id=$id) state=${parsed.state} group=$groupLabel " +
                "NEVER_BLANK=${yn(parsed.hasNeverBlank)} PRIVATE=${yn(parsed.hasPrivate)} " +
                "OWN_GROUP=${yn(parsed.hasOwnGroup)} ALWAYS_UNLOCKED=${yn(parsed.hasAlwaysUnlocked)} " +
                "TRUSTED=${yn(parsed.hasTrusted)} screenOffSafe=${parsed.isScreenOffSafe}"
        )
        return parsed
    }

    private fun runShizukuCmdWithOutput(cmd: Array<String>): String {
        return try {
            val method = Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            ).apply { isAccessible = true }
            val proc = method.invoke(null, cmd, null, null) as Process
            val stdout = proc.inputStream.bufferedReader().use { it.readText() }
            val stderr = proc.errorStream.bufferedReader().use { it.readText() }
            proc.waitFor()
            if (stderr.isNotBlank()) "$stdout\n[STDERR]\n$stderr" else stdout
        } catch (t: Throwable) {
            "Shizuku exec error: ${t.javaClass.simpleName}: ${t.message}"
        }
    }

    private fun runShizukuCmd(cmd: Array<String>): Boolean {
        return try {
            val method = Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            ).apply { isAccessible = true }
            val proc = method.invoke(null, cmd, null, null) as Process
            proc.waitFor() == 0
        } catch (_: Throwable) {
            false
        }
    }

    fun isShizukuReady(): Boolean {
        return try {
            Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
    }

    fun requestShizukuPermission(requestCode: Int = 1001): Boolean {
        return try {
            if (Shizuku.pingBinder() && Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                Shizuku.requestPermission(requestCode)
                true
            } else {
                false
            }
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Launches Amap (com.autonavi.minimap) onto the VirtualDisplay.
     */
    fun launchAppOnVirtualDisplay(packageName: String = "com.autonavi.minimap"): Boolean {
        val targetDisplayId = displayId
        if (targetDisplayId <= 0) return false

        val launchIntent = context.packageManager.getLaunchIntentForPackage(packageName)
            ?: Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
                setClassName(packageName, "com.autonavi.map.activity.SplashActivity")
            }
        launchIntent.addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
        )

        if (isShizukuReady()) {
            val comp = launchIntent.component?.flattenToShortString()
                ?: "$packageName/com.autonavi.map.activity.SplashActivity"
            if (launchViaShizukuShell(comp, targetDisplayId)) return true
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val options = ActivityOptions.makeBasic().apply {
                setLaunchDisplayId(targetDisplayId)
            }
            return try {
                context.startActivity(launchIntent, options.toBundle())
                true
            } catch (_: Throwable) {
                false
            }
        }
        return false
    }

    private fun launchViaShizukuShell(component: String, targetDisplayId: Int): Boolean {
        if (!isShizukuReady()) return false
        val cmd = arrayOf(
            "am", "start",
            "--display", targetDisplayId.toString(),
            "--activity-exclude-from-recents",
            "--activity-single-top",
            "-n", component
        )
        return runShizukuCmd(cmd)
    }

    fun release(blocking: Boolean = false) {
        val vd = virtualDisplay
        val idm = shizukuDisplayManager
        val cb = shizukuDisplayCallback
        val id = displayId
        virtualDisplay = null
        shizukuDisplayManager = null
        shizukuDisplayCallback = null
        shizukuDisplayId = -1
        if (vd == null && (idm == null || cb == null)) return

        val cleanup: () -> Unit = {
            if (id > 0 && isShizukuReady()) {
                // Stop Amap before releasing the VirtualDisplay so Android does not
                // reparent its task back onto the phone's main display.
                runShizukuCmd(arrayOf("am", "force-stop", "com.autonavi.minimap"))
            }
            if (idm != null && cb != null) {
                runCatching {
                    val cbInterface = Class.forName("android.hardware.display.IVirtualDisplayCallback")
                    val rel = idm.javaClass.getMethod("releaseVirtualDisplay", cbInterface)
                    rel.invoke(idm, cb)
                }
            }
            runCatching { vd?.release() }
            Unit
        }
        if (blocking) {
            cleanup()
        } else {
            Thread(cleanup, "VirtualDisplayRelease").start()
        }
    }

    companion object {
        internal data class ActualDisplayFlags(
            val displayId: Int,
            val state: String,
            val groupId: Int?,
            val hasNeverBlank: Boolean,
            val hasPrivate: Boolean,
            val hasOwnGroup: Boolean,
            val hasAlwaysUnlocked: Boolean,
            val hasTrusted: Boolean
        ) {
            /**
             * Confirmed unsafe only when the system placed our display into main Group 0
             * AND stripped FLAG_NEVER_BLANK (e.g. Honor MagicOS 11 when OWN_DISPLAY_GROUP is set).
             */
            val isScreenOffSafe: Boolean
                get() = hasNeverBlank || groupId != 0
        }

        internal fun parseActualDisplayFlags(id: Int, raw: String): ActualDisplayFlags? {
            val vdLines = raw.lines().filter { it.contains("NS125LA-CastDisplay") }
            if (vdLines.isEmpty()) return null
            val deviceLine = vdLines.firstOrNull { it.contains("DisplayDeviceInfo") } ?: vdLines.first()
            val combined = vdLines.joinToString("\n")

            val groupId = Regex("displayId\\s+$id,\\s*displayGroupId\\s+(\\d+)")
                .find(raw)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: Regex("mDisplayId=$id\\s*\\n(?:[^\\n]*\\n){0,4}?\\s*mDisplayGroupId=(\\d+)")
                    .find(raw)?.groupValues?.getOrNull(1)?.toIntOrNull()

            val state = Regex("state\\s+([A-Z_]+)").find(deviceLine)?.groupValues?.getOrNull(1) ?: "未知"
            return ActualDisplayFlags(
                displayId = id,
                state = state,
                groupId = groupId,
                hasNeverBlank = combined.contains("FLAG_NEVER_BLANK"),
                hasPrivate = combined.contains("FLAG_PRIVATE"),
                hasOwnGroup = combined.contains("FLAG_OWN_DISPLAY_GROUP"),
                hasAlwaysUnlocked = combined.contains("FLAG_ALWAYS_UNLOCKED"),
                hasTrusted = combined.contains("FLAG_TRUSTED")
            )
        }

        fun describeDevice(): String {
            val extras = listOf(
                "hw_sc.build.platform.version",
                "ro.build.version.emui"
            ).mapNotNull { key ->
                readSystemProperty(key).takeIf { it.isNotBlank() }?.let { "$key=$it" }
            }
            return buildString {
                append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                append(" (Android ").append(Build.VERSION.RELEASE)
                append(" / API ").append(Build.VERSION.SDK_INT).append(')')
                if (Build.DISPLAY.isNotBlank()) append(" build=").append(Build.DISPLAY)
                if (extras.isNotEmpty()) append(' ').append(extras.joinToString(" "))
            }
        }

        private fun readSystemProperty(key: String): String {
            return runCatching {
                val cls = Class.forName("android.os.SystemProperties")
                cls.getMethod("get", String::class.java, String::class.java)
                    .invoke(null, key, "") as? String
            }.getOrNull().orEmpty()
        }

        // Hidden DisplayManager flags
        private const val VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL = 1 shl 8
        private const val VIRTUAL_DISPLAY_FLAG_TRUSTED = 1 shl 10
        private const val VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP = 1 shl 11
        private const val VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED = 1 shl 12
    }
}
