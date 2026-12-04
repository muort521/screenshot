package io.github.a422015028.screenshot

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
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
                try {
                    hookOnResume()
                } catch (ignored: Throwable) {
                }
            }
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
        val systemServerCl = windowStateClazz.classLoader
        val isSecureLockedMethod = windowStateClazz.getDeclaredMethod("isSecureLocked")
        hook(isSecureLockedMethod).intercept { chain ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val walker = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE)
                val match = walker.walk { frames ->
                    frames.anyMatch { frame ->
                        frame.declaringClass != null &&
                            frame.declaringClass.classLoader == systemServerCl &&
                            (frame.methodName == "setInitialSurfaceControlProperties" ||
                                frame.methodName == "createSurfaceLocked")
                    }
                }
                if (match) return@intercept chain.proceed()
            } else {
                val stackTrace = Throwable().stackTrace
                for (frame in stackTrace) {
                    val name = frame.methodName
                    try {
                        if ((name == "setInitialSurfaceControlProperties" ||
                                name == "createSurfaceLocked") &&
                            classLoader.loadClass(frame.className).classLoader == systemServerCl
                        ) {
                            return@intercept chain.proceed()
                        }
                    } catch (ignored: ClassNotFoundException) {
                    }
                }
            }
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

    private fun hookOplus(classLoader: ClassLoader) {
        // caller: com.android.server.wm.OplusLongshotWindowDump#dumpWindows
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

    private fun hookOnResume() {
        val method = Activity::class.java.getDeclaredMethod("onResume")
        hook(method).intercept { chain ->
            val activity = chain.thisObject as Activity
            AlertDialog.Builder(activity)
                .setTitle("Enable Screenshot")
                .setMessage("Incorrect module usage, remove this app from scope.")
                .setCancelable(false)
                .setPositiveButton("OK") { _, _ -> System.exit(0) }
                .show()
            chain.proceed()
        }
    }
}
