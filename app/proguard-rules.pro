# Hook 侧类由框架在运行时提供，不参与混淆裁剪。
-keep class com.hideappicon.LauncherFilterHook { *; }
-keep class io.github.libxposed.** { *; }
