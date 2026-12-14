# Screenshot（反禁用截屏录屏）

强制允许截屏、录屏与投屏的 LSPosed / Vector 模块。基于 libxposed API 102，纯 Kotlin。

除了常见的 `FLAG_SECURE`，本模块还处理了两条容易被忽略的拦截：Android 14+ 的图层级「跳过截屏」标记（`SurfaceControl.Transaction#setSkipScreenshot`），以及「最近任务不给我拍缩略图」（`Activity#setRecentsScreenshotEnabled(false)`）。

## 作用域（重要）

**作用域可以勾选任何应用，越全越不容易踩坑。** 模块的客户端 hook 只会注入到你勾选的进程里，没有勾的 App 无法被处理。

必须勾选：

- `system` —— 必需，用于 system_server 侧的窗口判定与抓取参数；
- **所有你想截屏 / 录屏的应用**，尤其是下面这类：
  - 使用了 `SurfaceControl.Transaction#setSkipScreenshot(true)` 的 App（表现为屏幕上看得到、截出来是一块纯灰，`isSecure` 却仍是 false）；
  - 使用了 `SurfaceView` / `SurfaceControlViewHost` 自绘界面的 App；
  - 设置了 `FLAG_SECURE` 或禁用了最近任务缩略图的 App。

**排查口诀：哪个 App 截屏不到，就把它加进作用域，然后强杀该 App 重开。** 只勾 `system` / `com.android.systemui` / `com.oplus.screenshot` 对本机截屏能力有帮助，但拦不住 App 自己创建的那些图层。

## 功能特性

- 清除 `Window` 的 `FLAG_SECURE`（`addFlags` / `setFlags`）；
- 强制 `SurfaceControl.Builder#setSecure`、`SurfaceControl.Transaction#setSecure`、`SurfaceView#setSecure` 传入 `false`；
- 清除 Android 14+ 的图层级「跳过截屏」标记 `SurfaceControl.Transaction#setSkipScreenshot(true)`，解决「肉眼有画面、截图全灰」；
- 强制 `Activity#setRecentsScreenshotEnabled(true)`，恢复最近任务里的真实缩略图；
- system_server 侧：`WindowState.isSecureLocked` 恒为 `false`，抓取参数强制为 `CAPTURE` 策略；
- **不破坏投屏**：`com.oplus.cast`（手机投屏）、`com.oplus.linker`（OPPO 互联 / 设备互联）、Car+ 车联、`com.heytap.opluscarlink`、`com.hpplay*` 等投屏栈创建的虚拟显示不会被强制标记为 SECURE，也不会被改写显示尺寸，避免电脑端一直卡在「加载中」没有画面。

## 工作原理

| Hook | 目标 | 作用 |
| --- | --- | --- |
| `Window.addFlags(int)` | 应用进程 | 清除 `FLAG_SECURE` |
| `Window.setFlags(int, int)` | 应用进程 | 清除 `FLAG_SECURE` |
| `SurfaceControl.Builder#setSecure(boolean)` | 应用进程 | 强制 `false` |
| `SurfaceControl.Transaction#setSecure(SurfaceControl, boolean)` | 应用进程 | 强制 `false` |
| `SurfaceView.setSecure(boolean)` | 应用进程 | 强制 `false` |
| `SurfaceControl.Transaction#setSkipScreenshot(SurfaceControl, boolean)` | 应用进程 + system_server | 强制 `false`（Android 14+ 图层「跳过截屏」） |
| `Activity.setRecentsScreenshotEnabled(boolean)` | 应用进程 | 强制 `true`（恢复最近任务缩略图） |
| `WindowState.isSecureLocked()` | system_server | 恒返回 `false` |
| `ScreenCapture*Params/Args$Builder#setSecureContentPolicy(int)` | system_server | 强制 `1`（CAPTURE，不涂掉安全图层） |

## 支持环境

- Android 12 – 17（SDK 31 – 37）；ColorOS / OxygenOS（一加、OPPO、真我）已实测，HyperOS / OneUI / Flyme 做了对应适配；
- 框架：支持 libxposed API 102 的框架（Vector，或新版 LSPosed）；
- 作用域：`system` + 需要截屏的应用（可勾选任何 App）。

## 使用

1. 安装支持 libxposed API 102 的框架（Vector，或新版 LSPosed）；
2. 安装本模块 APK，在框架中启用模块并勾选作用域：`system` 必需，再勾上要截屏的 App；
3. 强杀目标 App 后重新打开（system_server 侧改动需要重启或软重启系统才生效）。

## 构建

环境要求：JDK 21、Android SDK 37（`build-tools 37.0.0`）、Gradle（使用仓库内 wrapper）。

Debug 包（无需签名）：

```bash
./gradlew assembleDebug
```

Release 包（需要 `app/signing.properties`，`release.keystore` 与 `signing.properties` 均被 `.gitignore` 忽略，不提交）：

```properties
STORE_FILE=release.keystore
STORE_PASSWORD=<你的密码>
KEY_ALIAS=<别名>
KEY_PASSWORD=<密钥密码>
```

```bash
./gradlew assembleRelease
```

## 免责声明

本项目仅用于解除你自己设备上的截屏限制，请遵守当地法律法规与目标应用的服务条款，勿用于窃取他人隐私或侵权内容。由此产生的一切后果由使用者自行承担。