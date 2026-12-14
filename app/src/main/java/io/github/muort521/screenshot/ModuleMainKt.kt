package io.github.muort521.screenshot

import android.annotation.SuppressLint
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Process
import android.util.Log
import android.view.SurfaceControl
import androidx.annotation.RequiresApi
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import java.util.Locale
import java.util.function.BiConsumer
import java.util.function.BiPredicate

@SuppressLint("PrivateApi", "BlockedPrivateApi")
class ModuleMainKt : XposedModule() {

    companion object {
        private const val TAG = "DisableFlagSecure"
        private const val SYSTEMUI = "com.android.systemui"
        private const val OPLUS_APPPLATFORM = "com.oplus.appplatform"
        private const val OPLUS_SCREENSHOT = "com.oplus.screenshot"
        private const val FLYME_SYSTEMUIEX = "com.flyme.systemuiex"
        private const val MIUI_SCREENSHOT = "com.miui.screenshot"
        private const val OPLUS_SCREENRECORDER = "com.oplus.screenrecorder"
        private const val ANDROID_17 = 37

        /**
         * 投屏 / 镜像类应用：它们创建的虚拟显示**不能**被强制标记为 SECURE。
         *
         * 这些应用（ColorOS 的「手机投屏」HeyCast、OPPO 互联 / 设备互联 OPSynergy、HiCar 类车机、
         * 类乐播 SDK 的投屏）都是「MediaProjection + 自建输出 Surface + 硬件编码器」这套链路：
         * 画面由 SurfaceFlinger 合成到应用自己传进来的 Surface 上，再交给 MediaCodec 编码后
         * 发到电脑。一旦这个虚拟显示被标成安全显示，合成/输出就走受保护通路，普通（非 secure）
         * 编码器拿不到可用帧，电脑端就一直卡在「加载中」而不出画面。
         */
        private val CAST_PACKAGES = setOf(
            "com.oplus.cast",            // 手机投屏 (HeyCast)
            "com.oplus.linker",          // 设备互联 / OPPO 互联 (OPSynergy)
            "com.oplus.ocar",            // Car+ 车联
            "com.heytap.opluscarlink"    // CarLink
        )
        private val CAST_PACKAGE_PREFIXES = arrayOf(
            "com.hpplay",                // 投屏 SDK
            "com.coloros.synergy",
            "com.oplus.synergy",
            "com.heytap.synergy"
        )
        /**
         * 显示名兜底：投屏服务在 system_server 里代应用建显示时，包名可能拿不到（android/1000），
         * 只能看显示名。
         */
        private val CAST_DISPLAY_NAME_HINTS = arrayOf(
            "cast", "synergy", "hpplay", "wifi-display", "wireless_display", "screenshare"
        )
        /** 设为 1 时完全恢复「所有虚拟显示都强制 SECURE」的旧行为（排障开关）。 */
        private const val PROP_DISABLE_SECURE_DISPLAY = "persist.sys.screenshot.disable_secure_display"
    }

    /** 图层「跳过截屏」标记每次被清掉都记日志会刷屏，只记首次。 */
    private val skipScreenshotLogged = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 当前线程正在创建的是不是投屏显示；跨 hook（DisplayControl）传递放行决定。 */
    private val castDisplayInProgress = ThreadLocal<Boolean>()

    private fun isCastDisplay(packageName: String?, displayName: String?): Boolean {
        val pkg = packageName.orEmpty()
        if (pkg.isNotEmpty()) {
            if (CAST_PACKAGES.contains(pkg)) return true
            if (CAST_PACKAGE_PREFIXES.any { pkg.startsWith(it) }) return true
        }
        val name = displayName.orEmpty().lowercase(Locale.ROOT)
        return name.isNotEmpty() && CAST_DISPLAY_NAME_HINTS.any { name.contains(it) }
    }

    /** DisplayControl.createVirtualDisplay 的 uniqueId 通常形如 virtual:包名:xxx。 */
    private fun isCastUniqueId(uniqueId: String?): Boolean {
        val id = uniqueId.orEmpty()
        if (id.isEmpty()) return false
        return CAST_PACKAGES.any { id.contains(it) } || CAST_PACKAGE_PREFIXES.any { id.contains(it) }
    }

    private fun secureDisplayDisabled(): Boolean = try {
        val clazz = Class.forName("android.os.SystemProperties")
        val get = clazz.getMethod("get", String::class.java, String::class.java)
        (get.invoke(null, PROP_DISABLE_SECURE_DISPLAY, "") as? String) == "1"
    } catch (ignored: Throwable) {
        false
    }

    override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
        // Kotlin 的 hook lambda 里 this 即外层类，无需 module 静态引用
    }

    override fun onSystemServerStarting(param: XposedModuleInterface.SystemServerStartingParam) {
        val classLoader = param.classLoader

        try {
            deoptimizeSystemServer(classLoader)
        } catch (t: Throwable) {
            log(Log.ERROR, TAG, "deoptimize system server failed", t)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            // Screen record detection (V~Baklava)
            try {
                hookWindowManagerService(classLoader)
            } catch (t: Throwable) {
                log(Log.ERROR, TAG, "hook WindowManagerService failed", t)
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // Screenshot detection (U~Baklava)
            try {
                hookActivityTaskManagerService(classLoader)
            } catch (t: Throwable) {
                log(Log.ERROR, TAG, "hook ActivityTaskManagerService failed", t)
            }

            // Xiaomi HyperOS (U~Baklava)
            try {
                hookHyperOS(classLoader)
            } catch (ignored: ClassNotFoundException) {
            } catch (t: Throwable) {
                log(Log.ERROR, TAG, "hook HyperOS failed", t)
            }
        }

        // ScreenCapture in WindowManagerService (S~Baklava)
        try {
            hookScreenCapture(classLoader)
        } catch (t: Throwable) {
            log(Log.ERROR, TAG, "hook ScreenCapture failed", t)
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // Blackout permission check (S~T)
            try {
                hookActivityManagerService(classLoader)
            } catch (t: Throwable) {
                log(Log.ERROR, TAG, "hook ActivityManagerService failed", t)
            }
        }

        // WifiDisplay (S~Baklava) / OverlayDisplay (S~Baklava) / VirtualDisplay (U~Baklava)
        try {
            hookDisplayControl(classLoader)
        } catch (t: Throwable) {
            log(Log.ERROR, TAG, "hook DisplayControl failed", t)
        }

        // VirtualDisplay with MediaProjection (S~Baklava)
        try {
            hookVirtualDisplayAdapter(classLoader)
        } catch (t: Throwable) {
            log(Log.ERROR, TAG, "hook VirtualDisplayAdapter failed", t)
        }

        // OneUI
        try {
            hookScreenshotHardwareBuffer(classLoader)
        } catch (t: Throwable) {
            if (t !is ClassNotFoundException) {
                log(Log.ERROR, TAG, "hook ScreenshotHardwareBuffer failed", t)
            }
        }
        try {
            hookOneUI(classLoader)
        } catch (t: Throwable) {
            if (t !is ClassNotFoundException) {
                log(Log.ERROR, TAG, "hook OneUI failed", t)
            }
        }

        // secureLocked flag
        try {
            hookWindowState(classLoader)
        } catch (t: Throwable) {
            log(Log.ERROR, TAG, "hook WindowState failed", t)
        }

        // 安全内容策略：WMS.screenCapture 会把 ScreenCaptureParams 里的
        // mSecureContentPolicy(默认 0=REDACT) 原样塞进 DisplayCaptureArgs，
        // 0 会导致安全图层被涂掉（截图全灰）。统一改成 1(CAPTURE)。
        try {
            hookSecureContentPolicy(classLoader)
        } catch (t: Throwable) {
            log(Log.ERROR, TAG, "hook SecureContentPolicy failed", t)
        }

        // SurfaceControl 事务级「跳过截屏」标记
        try {
            hookSkipScreenshot(classLoader)
        } catch (t: Throwable) {
            log(Log.ERROR, TAG, "hook SkipScreenshot failed", t)
        }

        // oplus dumpsys
        try {
            hookOplus(classLoader)
        } catch (t: Throwable) {
            if (t !is ClassNotFoundException) {
                log(Log.ERROR, TAG, "hook Oplus failed", t)
            }
        }
    }

    @SuppressLint("PrivateApi")
    override fun onPackageReady(param: XposedModuleInterface.PackageReadyParam) {
        if (!param.isFirstPackage) return

        val classLoader = param.classLoader
        val pn = param.packageName
        when (pn) {
            OPLUS_SCREENSHOT -> {
                // Oplus Screenshot 15.0.0
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                    try {
                        hookOplusScreenCapture(classLoader)
                    } catch (t: Throwable) {
                        if (t !is ClassNotFoundException) {
                            log(Log.ERROR, TAG, "hook OplusScreenCapture failed", t)
                        }
                    }
                }
                // fall-through
                hookOplusHardwareBuffer(classLoader)
                hookScreenshotHardwareBufferSafe(classLoader)
                // fall-through（OPLUS_SCREENSHOT.equals(pn) 恒真）
                hookScreenCaptureSafe(classLoader)
            }
            FLYME_SYSTEMUIEX -> {
                hookOplusHardwareBuffer(classLoader)
                hookScreenshotHardwareBufferSafe(classLoader)
                // fall-through（SDK < U 时才 hook ScreenCapture）
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    hookScreenCaptureSafe(classLoader)
                }
            }
            OPLUS_APPPLATFORM -> {
                hookOplusHardwareBuffer(classLoader)
                hookScreenshotHardwareBufferSafe(classLoader)
                // fall-through（OPLUS_APPPLATFORM.equals(pn) 恒真）
                hookScreenCaptureSafe(classLoader)
            }
            SYSTEMUI, MIUI_SCREENSHOT -> {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    hookScreenCaptureSafe(classLoader)
                }
            }
            OPLUS_SCREENRECORDER -> {
                hookOplusHardwareBuffer(classLoader)
                hookOplusInfoMonitor(classLoader)
            }
            else -> {
                // 客户端侧清理：把 FLAG_SECURE 从窗口和 SurfaceControl 上拿掉。
                // 关键场景：整块 UI 都画在 SurfaceView 里（如 com.ss.android.ugc.aweme.yyds），
                // 窗口的 FLAG_SECURE 会让 SurfaceView 子图层以 secure 创建
                // （SurfaceFlinger 里是 "(Secure) ...（BLAST)#422 isSecure=true"），
                // 这种图层只有 App 进程自己能改，system_server 侧无解。
                try {
                    hookAppSecure(classLoader)
                } catch (t: Throwable) {
                    log(Log.ERROR, TAG, "hook AppSecure failed", t)
                }
                try {
                    hookSkipScreenshot(classLoader)
                } catch (t: Throwable) {
                    log(Log.ERROR, TAG, "hook SkipScreenshot(app) failed", t)
                }
                // 最近任务缩略图是另一条开关：Activity.setRecentsScreenshotEnabled(false)
                // 会让 system_server 不给该任务拍快照，最近任务里只剩一张空白卡片。
                try {
                    hookRecentsScreenshot(classLoader)
                } catch (t: Throwable) {
                    log(Log.ERROR, TAG, "hook RecentsScreenshot failed", t)
                }
            }
        }
    }

    private val FLAG_SECURE_BIT = 0x2000

    private fun hookAppSecure(classLoader: ClassLoader) {
        // 1) Window.addFlags / setFlags
        try {
            val windowClazz = classLoader.loadClass("android.view.Window")
            for (m in windowClazz.declaredMethods) {
                when (m.name) {
                    "addFlags" -> hook(m).intercept { chain ->
                        val args = chain.args.toTypedArray()
                        args[0] = (args[0] as Int) and FLAG_SECURE_BIT.inv()
                        chain.proceed(args)
                    }
                    "setFlags" -> hook(m).intercept { chain ->
                        val args = chain.args.toTypedArray()
                        val mask = args[1] as Int
                        if ((mask and FLAG_SECURE_BIT) != 0) {
                            args[0] = (args[0] as Int) and FLAG_SECURE_BIT.inv()
                            args[1] = mask or FLAG_SECURE_BIT
                        }
                        chain.proceed(args)
                    }
                }
            }
        } catch (t: Throwable) {
            if (t !is ClassNotFoundException) {
                log(Log.ERROR, TAG, "hook Window flags failed", t)
            }
        }

        // 2) SurfaceControl.Builder.setSecure —— 真正决定图层安全性的地方
        try {
            val builderClazz = classLoader.loadClass("android.view.SurfaceControl\$Builder")
            val setSecure = builderClazz.getDeclaredMethod("setSecure", Boolean::class.javaPrimitiveType)
            hook(setSecure).intercept { chain ->
                chain.proceed(arrayOf<Any?>(false))
            }
        } catch (ignored: ClassNotFoundException) {
        } catch (ignored: NoSuchMethodException) {
        } catch (t: Throwable) {
            log(Log.ERROR, TAG, "hook SurfaceControl.setSecure failed", t)
        }

        // 3) SurfaceControl.Transaction.setSecure(SurfaceControl, boolean)
        //    SurfaceView 真正下发安全标记走的是 Transaction，不是 Builder
        try {
            val txClazz = classLoader.loadClass("android.view.SurfaceControl\$Transaction")
            for (m in txClazz.declaredMethods) {
                if (m.name == "setSecure" && m.parameterTypes.size == 2) {
                    hook(m).intercept { chain ->
                        val args = chain.args.toTypedArray()
                        args[1] = false
                        chain.proceed(args)
                    }
                }
            }
        } catch (ignored: ClassNotFoundException) {
        } catch (t: Throwable) {
            log(Log.ERROR, TAG, "hook Transaction.setSecure failed", t)
        }

        // 4) SurfaceView.setSecure（部分机型/版本才有）
        try {
            val sv = classLoader.loadClass("android.view.SurfaceView")
            val setSecure = sv.getDeclaredMethod("setSecure", Boolean::class.javaPrimitiveType)
            hook(setSecure).intercept { chain ->
                chain.proceed(arrayOf<Any?>(false))
            }
        } catch (ignored: Throwable) {
        }
    }

    /**
     * Android 14+ 引入的 SurfaceControl 事务级「跳过截屏」标记：
     *   SurfaceControl.Transaction#setSkipScreenshot(SurfaceControl, boolean)
     * 图层带上这个标记后，屏幕上看得到、但 screencap / 录屏 / 小布识屏
     * 等所有抓取路径都拿不到它（表现就是一块纯灰），而 isSecure 仍是 false。
     * 这与 com.ss.android.ugc.aweme.yyds 的现场证据完全一致，这里统一强制关掉。
     */
    private fun hookSkipScreenshot(classLoader: ClassLoader) {
        try {
            val txClazz = classLoader.loadClass("android.view.SurfaceControl\$Transaction")
            var hooked = 0
            for (m in txClazz.declaredMethods) {
                if (m.name != "setSkipScreenshot") continue
                if (m.parameterTypes.size != 2) continue
                hook(m).intercept { chain ->
                    val args = chain.args.toTypedArray()
                    if (args[1] == true) {
                        args[1] = false
                        // 每帧都会调用，只在首次命中时记一条 DEBUG，避免刷屏
                        if (skipScreenshotLogged.compareAndSet(false, true)) {
                            log(Log.DEBUG, TAG, "setSkipScreenshot(true) -> forced false")
                        }
                    }
                    chain.proceed(args)
                }
                hooked++
            }
            if (hooked == 0) log(Log.ERROR, TAG, "setSkipScreenshot not found")
        } catch (ignored: ClassNotFoundException) {
        } catch (t: Throwable) {
            log(Log.ERROR, TAG, "hook setSkipScreenshot failed", t)
        }
    }

    /**
     * Activity#setRecentsScreenshotEnabled(false) 是「最近任务不给我拍缩略图」的开关。
     * 它和 FLAG_SECURE、图层 skipScreenshot 都不是一回事：system_server 侧的
     * TaskSnapshotController 依据这个状态直接跳过抓取，最近任务里就是一张空白卡。
     * 这里在客户端把它一律改回 true，从源头不产生这个状态。
     */
    private fun hookRecentsScreenshot(classLoader: ClassLoader) {
        try {
            val activityClazz = classLoader.loadClass("android.app.Activity")
            val method = activityClazz.getDeclaredMethod(
                "setRecentsScreenshotEnabled", Boolean::class.javaPrimitiveType
            )
            hook(method).intercept { chain ->
                chain.proceed(arrayOf<Any?>(true))
            }
        } catch (ignored: ClassNotFoundException) {
        } catch (ignored: NoSuchMethodException) {
        } catch (t: Throwable) {
            log(Log.ERROR, TAG, "hook setRecentsScreenshotEnabled failed", t)
        }
    }

    private fun hookScreenshotHardwareBufferSafe(classLoader: ClassLoader) {
        try {
            hookScreenshotHardwareBuffer(classLoader)
        } catch (t: Throwable) {
            if (t !is ClassNotFoundException) {
                log(Log.ERROR, TAG, "hook ScreenshotHardwareBuffer failed", t)
            }
        }
    }

    private fun hookScreenCaptureSafe(classLoader: ClassLoader) {
        try {
            hookScreenCapture(classLoader)
        } catch (t: Throwable) {
            log(Log.ERROR, TAG, "hook ScreenCapture failed", t)
        }
    }

    private fun deoptimizeSystemServer(classLoader: ClassLoader) {
        deoptimizeMethods(
            classLoader.loadClass("com.android.server.wm.WindowStateAnimator"),
            "createSurfaceLocked"
        )

        deoptimizeMethods(
            classLoader.loadClass("com.android.server.wm.WindowManagerService"),
            "relayoutWindow"
        )

        for (i in 0 until 20) {
            try {
                val clazz = classLoader.loadClass(
                    "com.android.server.wm.RootWindowContainer\$\$ExternalSyntheticLambda$i"
                )
                if (BiConsumer::class.java.isAssignableFrom(clazz)) {
                    deoptimizeMethods(clazz, "accept")
                }
            } catch (ignored: ClassNotFoundException) {
            }
            try {
                val clazz = classLoader.loadClass("com.android.server.wm.DisplayContent\$$i")
                if (BiPredicate::class.java.isAssignableFrom(clazz)) {
                    deoptimizeMethods(clazz, "test")
                }
            } catch (ignored: ClassNotFoundException) {
            }
        }
    }

    private fun deoptimizeMethods(clazz: Class<*>, vararg names: String) {
        val list = names.asList()
        clazz.declaredMethods
            .filter { list.contains(it.name) }
            .forEach { deoptimize(it) }
    }

    private fun hookWindowState(classLoader: ClassLoader) {
        val windowStateClazz = classLoader.loadClass("com.android.server.wm.WindowState")
        val isSecureLockedMethod = windowStateClazz.getDeclaredMethod("isSecureLocked")
        // 无条件返回 false：包括 setInitialSurfaceControlProperties / createSurfaceLocked
        // 这两个“创建图层”的调用点，让 SurfaceControl 从一开始就不带 secure 标记。
        // 旧实现在这两个调用点放行原始返回值，导致 onCreate 里就 addFlags(FLAG_SECURE)
        // 的窗口（如 com.ss.android.ugc.aweme.yyds）图层天生 secure，截图时仍被涂灰。
        hook(isSecureLockedMethod).intercept { chain ->
            return@intercept false
        }
    }

    private fun hookScreenCapture(classLoader: ClassLoader) {
        val screenCaptureClazz: Class<*>
        val captureArgsClazz: Class<*>
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA &&
            Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.BAKLAVA_1
        ) {
            screenCaptureClazz = classLoader.loadClass("android.window.ScreenCaptureInternal")
            captureArgsClazz = classLoader.loadClass("android.window.ScreenCaptureInternal\$CaptureArgs")
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            screenCaptureClazz = classLoader.loadClass("android.window.ScreenCapture")
            captureArgsClazz = classLoader.loadClass("android.window.ScreenCapture\$CaptureArgs")
        } else {
            screenCaptureClazz = SurfaceControl::class.java
            captureArgsClazz = classLoader.loadClass("android.view.SurfaceControl\$CaptureArgs")
        }
        val captureSecureLayersField = captureArgsClazz.getDeclaredField(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA &&
                Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.BAKLAVA_1
            ) "mSecureContentPolicy" else "mCaptureSecureLayers"
        )
        captureSecureLayersField.isAccessible = true
        val hooker = XposedInterface.Hooker { chain ->
            val captureArgs = chain.getArg(0)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA &&
                    Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.BAKLAVA_1
                ) {
                    captureSecureLayersField.set(captureArgs, 1)
                } else {
                    captureSecureLayersField.set(captureArgs, true)
                }
            } catch (t: IllegalAccessException) {
                log(Log.ERROR, TAG, "ScreenCaptureHooker failed", t)
            }
            chain.proceed()
        }
        hookMethods(screenCaptureClazz, hooker, "nativeCaptureDisplay")
        hookMethods(screenCaptureClazz, hooker, "nativeCaptureLayers")
    }

    private fun hookDisplayControl(classLoader: ClassLoader) {
        val displayControlClazz: Class<*> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            classLoader.loadClass("com.android.server.display.DisplayControl")
        } else {
            SurfaceControl::class.java
        }
        val systemServerCl = displayControlClazz.classLoader
        val methodName = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            "createVirtualDisplay"
        } else {
            "createDisplay"
        }
        // Android 17 (SDK 37) adds an overload (String, boolean, boolean, String, int, float) next to
        // (String, boolean); there, hook every overload that starts with (name, secure). Older
        // releases keep hooking only the (String, boolean) overload, exactly as before: their longer
        // overloads are also used by VirtualDisplayAdapter, which deliberately leaves displays of
        // ordinary apps alone.
        val methods = displayControlClazz.declaredMethods.filter {
            it.name == methodName &&
                it.parameterCount >= 2 &&
                it.parameterTypes[0] == String::class.java &&
                it.parameterTypes[1] == Boolean::class.javaPrimitiveType &&
                (it.parameterCount == 2 || Build.VERSION.SDK_INT >= ANDROID_17)
        }
        if (methods.isEmpty()) throw NoSuchMethodException("${displayControlClazz.name}.$methodName(String, boolean, ...)")
        methods.forEach { method ->
            hook(method).intercept { chain ->
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    val stackTrace = Throwable().stackTrace
                    for (frame in stackTrace) {
                        val name = frame.methodName
                        try {
                            if (name == "createVirtualDisplayLocked" &&
                                classLoader.loadClass(frame.className).classLoader == systemServerCl
                            ) {
                                return@intercept chain.proceed()
                            }
                        } catch (ignored: ClassNotFoundException) {
                        }
                    }
                }
                // 投屏显示保持非安全，否则合成结果进不了普通编码器的 Surface
                if (castDisplayInProgress.get() == true ||
                    isCastUniqueId(chain.getArg(0) as? String) ||
                    secureDisplayDisabled()
                ) {
                    return@intercept chain.proceed()
                }
                val args = chain.args.toTypedArray()
                args[1] = true
                return@intercept chain.proceed(args)
            }
        }
    }

    /** createVirtualDisplayLocked 的参数位置，按方法签名现场推导，避免写死下标。 */
    private class DisplayArgs(
        val projection: Int,
        val uid: Int,
        val packageName: Int,
        val displayName: Int,
        val flags: Int
    ) {
        companion object {
            fun from(types: Array<Class<*>>): DisplayArgs? {
                val flags = resolveFlagsIndex(types) ?: return null
                val found = types.indexOfFirst { it.name == "android.media.projection.IMediaProjection" }
                // 没有 IMediaProjection 时退回经典布局（S~Baklava 一致）：callback, projection, uid, pkg, name
                val projection = if (found >= 0) found else 1
                val uid = projection + 1
                if (uid >= types.size || types[uid] != Integer.TYPE) return null
                return DisplayArgs(
                    projection = projection,
                    uid = uid,
                    packageName = projection + 2,
                    displayName = projection + 3,
                    flags = flags
                )
            }

            /**
             * flags 紧跟在 Surface 参数之后。旧实现直接取「第 3 个参数之后第一个 int」，
             * 那个其实是 width，于是显示宽度被 or 上 0x80（+128px），尺寸和编码器 Surface
             * 对不上，同样会导致没有画面。
             */
            private fun resolveFlagsIndex(types: Array<Class<*>>): Int? {
                val surface = types.indexOfFirst { it == android.view.Surface::class.java }
                if (surface >= 0 && surface + 1 < types.size && types[surface + 1] == Integer.TYPE) {
                    return surface + 1
                }
                return null
            }
        }
    }

    private fun hookVirtualDisplayAdapter(classLoader: ClassLoader) {
        // createVirtualDisplayLocked lives in VirtualDisplayAdapter up to Android 16. On Android 17
        // (SDK 37) it is gone there and DisplayManagerService.createVirtualDisplayLocked takes over.
        val classNames = if (Build.VERSION.SDK_INT >= ANDROID_17) {
            listOf(
                "com.android.server.display.VirtualDisplayAdapter",
                "com.android.server.display.DisplayManagerService"
            )
        } else {
            // DisplayManagerService.createVirtualDisplayLocked also exists on Android 13-16 as the
            // caller of the adapter method; hooking it there would only duplicate the adapter hook.
            listOf("com.android.server.display.VirtualDisplayAdapter")
        }
        var hooked = 0
        for (name in classNames) {
            val clazz = try {
                classLoader.loadClass(name)
            } catch (ignored: ClassNotFoundException) {
                continue
            }
            for (method in clazz.declaredMethods) {
                if (method.name != "createVirtualDisplayLocked") continue
                val args = DisplayArgs.from(method.parameterTypes)
                if (args == null) {
                    log(Log.WARN, TAG, "unexpected createVirtualDisplayLocked signature: ${method.toGenericString()}")
                    continue
                }
                hook(method).intercept { chain -> onCreateVirtualDisplay(chain, args) }
                hooked++
                log(
                    Log.INFO, TAG,
                    "hooked ${clazz.simpleName}#createVirtualDisplayLocked uid=${args.uid} pkg=${args.packageName} name=${args.displayName} flags=${args.flags}"
                )
            }
        }
        if (hooked == 0 && Build.VERSION.SDK_INT >= ANDROID_17) {
            throw NoSuchMethodException("createVirtualDisplayLocked not found in VirtualDisplayAdapter or DisplayManagerService")
        }
    }

    private fun onCreateVirtualDisplay(chain: XposedInterface.Chain, args: DisplayArgs): Any? {
        val uid = chain.getArg(args.uid) as? Int ?: Process.SYSTEM_UID
        val projection = chain.getArg(args.projection)
        val packageName = chain.getArg(args.packageName) as? String
        val displayName = chain.getArg(args.displayName) as? String
        // 普通应用自己申请的虚拟显示（非 MediaProjection）：这里不动，保持既有行为
        if (uid >= Process.FIRST_APPLICATION_UID && projection == null) {
            return chain.proceed()
        }
        val secure = if (secureDisplayDisabled()) {
            false
        } else {
            !isCastDisplay(packageName, displayName)
        }
        val previous = castDisplayInProgress.get()
        castDisplayInProgress.set(!secure)
        try {
            if (!secure) {
                log(
                    Log.INFO, TAG,
                    "virtual display kept non-secure pkg=$packageName name=$displayName uid=$uid"
                )
                return chain.proceed()
            }
            val flags = chain.getArg(args.flags) as? Int ?: return chain.proceed()
            if ((flags and DisplayManager.VIRTUAL_DISPLAY_FLAG_SECURE) != 0) return chain.proceed()
            val newArgs = chain.args.toTypedArray()
            newArgs[args.flags] = flags or DisplayManager.VIRTUAL_DISPLAY_FLAG_SECURE
            return chain.proceed(newArgs)
        } finally {
            castDisplayInProgress.set(previous)
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun hookActivityTaskManagerService(classLoader: ClassLoader) {
        val activityTaskManagerServiceClazz = classLoader.loadClass("com.android.server.wm.ActivityTaskManagerService")
        val iBinderClazz = classLoader.loadClass("android.os.IBinder")
        val iScreenCaptureObserverClazz = classLoader.loadClass("android.app.IScreenCaptureObserver")
        val method = activityTaskManagerServiceClazz.getDeclaredMethod(
            "registerScreenCaptureObserver", iBinderClazz, iScreenCaptureObserverClazz
        )
        hook(method).intercept { null }
    }

    @RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
    private fun hookWindowManagerService(classLoader: ClassLoader) {
        val windowManagerServiceClazz = classLoader.loadClass("com.android.server.wm.WindowManagerService")
        val iScreenRecordingCallbackClazz = classLoader.loadClass("android.window.IScreenRecordingCallback")
        val method = windowManagerServiceClazz.getDeclaredMethod(
            "registerScreenRecordingCallback", iScreenRecordingCallbackClazz
        )
        hook(method).intercept { false }
    }

    private fun hookActivityManagerService(classLoader: ClassLoader) {
        val activityManagerServiceClazz = classLoader.loadClass("com.android.server.am.ActivityManagerService")
        val method = activityManagerServiceClazz.getDeclaredMethod(
            "checkPermission", String::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType
        )
        hook(method).intercept { chain ->
            val permission = chain.getArg(0)
            if ("android.permission.CAPTURE_BLACKOUT_CONTENT" == permission) {
                val args = chain.args.toTypedArray()
                args[0] = "android.permission.READ_FRAME_BUFFER"
                return@intercept chain.proceed(args)
            }
            chain.proceed()
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun hookHyperOS(classLoader: ClassLoader) {
        val windowManagerServiceImplClazz = classLoader.loadClass("com.android.server.wm.WindowManagerServiceImpl")
        hookMethods(windowManagerServiceImplClazz, XposedInterface.Hooker { false }, "notAllowCaptureDisplay")
    }

    private fun hookScreenshotHardwareBuffer(classLoader: ClassLoader) {
        val screenshotHardwareBufferClazz = classLoader.loadClass(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                "android.window.ScreenCapture\$ScreenshotHardwareBuffer"
            } else {
                "android.view.SurfaceControl\$ScreenshotHardwareBuffer"
            }
        )
        val method = screenshotHardwareBufferClazz.getDeclaredMethod("containsSecureLayers")
        hook(method).intercept { false }
    }

    private fun hookOplusHardwareBuffer(classLoader: ClassLoader) {
        try {
            val clazz = classLoader.loadClass("com.oplus.screenshot.OplusScreenCapture\$ScreenshotHardwareBuffer")
            val method = clazz.getDeclaredMethod("containsSecureLayers")
            hook(method).intercept { false }
        } catch (ignored: ClassNotFoundException) {
        } catch (ignored: NoSuchMethodException) {
        } catch (t: Throwable) {
            log(Log.ERROR, TAG, "hook Oplus ScreenshotHardwareBuffer failed", t)
        }
    }

    private fun hookOplusInfoMonitor(classLoader: ClassLoader) {
        try {
            val clazz = classLoader.loadClass("com.oplus.display.OplusInfoMonitor")
            for (method in clazz.declaredMethods) {
                if (method.name != "registerSfEvent") continue
                hook(method).intercept { chain ->
                    val listener = chain.getArg(0)
                    val tag = chain.getArg(2)
                    val listenerName = listener?.javaClass?.name ?: ""
                    if ("com.oplus.screenrecordersecure" == tag &&
                        listenerName.startsWith("com.oplus.screenrecorder.")
                    ) {
                        return@intercept null
                    }
                    chain.proceed()
                }
            }
        } catch (ignored: ClassNotFoundException) {
        } catch (t: Throwable) {
            log(Log.ERROR, TAG, "hook OplusInfoMonitor failed", t)
        }
    }

    @RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
    private fun hookOplusScreenCapture(classLoader: ClassLoader) {
        val oplusScreenCaptureClazz = classLoader.loadClass("com.oplus.screenshot.OplusScreenCapture\$CaptureArgs\$Builder")
        val method = oplusScreenCaptureClazz.getDeclaredMethod("setUid", Long::class.javaPrimitiveType)
        hook(method).intercept { chain ->
            val args = chain.args.toTypedArray()
            args[0] = -1L
            chain.proceed(args)
        }
    }

    /**
     * 强制把安全内容策略设为 CAPTURE(1)。
     *
     * 调用链（ColorOS 17 / Android 17 实测）：
     *   com.oplus.screenshot TaskCapture
     *     -> android.window.ScreenCapture.capture(ScreenCaptureParams, ...)
     *     -> IWindowManager.screenCapture(...)
     *     -> com.android.server.wm.WindowManagerService.screenCapture(...)
     *        argsBuilder.setSecureContentPolicy(params.getSecureContentPolicy())
     *     -> SystemServer 侧 DisplayCaptureArgs.Builder
     *
     * ScreenCaptureParams.Builder 里 mSecureContentPolicy 默认就是 0 = REDACT，
     * 也就是“安全图层涂掉”，所以任何 FLAG_SECURE 窗口截出来都是灰的。
     * 这里把 Builder 的 setSecureContentPolicy 全部改成 1 = CAPTURE。
     */
    private fun hookSecureContentPolicy(classLoader: ClassLoader) {
        val builderClasses = listOf(
            "android.window.ScreenCaptureInternal\$DisplayCaptureArgs\$Builder",
            "android.window.ScreenCaptureInternal\$CaptureArgs\$Builder",
            "android.window.ScreenCapture\$ScreenCaptureParams\$Builder",
            "android.view.SurfaceControl\$CaptureArgs\$Builder"
        )
        for (name in builderClasses) {
            try {
                val clazz = classLoader.loadClass(name)
                val method = clazz.getDeclaredMethod(
                    "setSecureContentPolicy", Int::class.javaPrimitiveType
                )
                hook(method).intercept { chain ->
                    val args = chain.args.toTypedArray()
                    args[0] = 1
                    chain.proceed(args)
                }
                log(Log.INFO, TAG, "forced secure content policy=CAPTURE on $name")
            } catch (ignored: ClassNotFoundException) {
            } catch (ignored: NoSuchMethodException) {
            } catch (t: Throwable) {
                log(Log.ERROR, TAG, "hook $name#setSecureContentPolicy failed", t)
            }
        }
    }

    private fun hookOplus(classLoader: ClassLoader) {
        val longshotMainClazz = classLoader.loadClass("com.android.server.wm.OplusLongshotMainWindow")
        hookMethods(longshotMainClazz, XposedInterface.Hooker { false }, "hasSecure")
    }

    private fun hookOneUI(classLoader: ClassLoader) {
        val wmScreenshotControllerClazz = classLoader.loadClass("com.android.server.wm.WmScreenshotController")
        hookMethods(wmScreenshotControllerClazz, XposedInterface.Hooker { true }, "canBeScreenshotTarget")
    }

    private fun hookMethods(clazz: Class<*>, hooker: XposedInterface.Hooker, vararg names: String) {
        val list = names.asList()
        clazz.declaredMethods
            .filter { list.contains(it.name) }
            .forEach { hook(it).intercept(hooker) }
    }
}
