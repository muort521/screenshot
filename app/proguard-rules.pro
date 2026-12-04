-dontwarn io.github.libxposed.annotation.**
-adaptresourcefilecontents META-INF/xposed/java_init.list
-keep,allowoptimization,allowobfuscation public class * extends io.github.libxposed.api.XposedModule {
    public <init>();
}
# 固定入口类名，避免 R8 重命名后 java_init.list 被改写成 "n" 之类的短名，
# 一旦资源适配失效会直接导致模块加载不到。
-keepnames class io.github.muort521.screenshot.ModuleMainKt
