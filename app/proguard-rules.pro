# Loaded by name from META-INF/xposed/java_init.list. Keep the public no-arg
# constructor, lifecycle callbacks, and the strong preference-listener field.
-keep class com.hai.helium.LauncherFilterHook { *; }

# Preserve callback entry points handed across the framework/service boundary.
-keepclassmembers class com.hai.helium.** implements io.github.libxposed.api.XposedInterface$Hooker {
    public java.lang.Object intercept(io.github.libxposed.api.XposedInterface$Chain);
}
-keepclassmembers class com.hai.helium.** implements io.github.libxposed.service.XposedServiceHelper$OnServiceListener {
    public void onServiceBind(io.github.libxposed.service.XposedService);
    public void onServiceDied(io.github.libxposed.service.XposedService);
}

# Packaged service code includes the provider, Binder interfaces and parcelables.
-keep class io.github.libxposed.service.** { *; }

# The desktop and system_server reflection targets (LauncherApps, ActivityThread,
# LauncherAppsService, and related types/members) are supplied by the OS.
# They are outside this APK's shrinker inputs. The libxposed API is compileOnly.

# Shizuku UserService & AIDL IPC (P3)
-keep class com.hai.helium.exec.IPrivilegedService { *; }
-keep class com.hai.helium.exec.IPrivilegedService$Stub { *; }
-keep class com.hai.helium.exec.PrivRequest { *; }
-keep class com.hai.helium.exec.PrivResult { *; }

# P8 自动冻结前台服务与开机广播接收器
-keep class com.hai.helium.restore.RefreezeService { *; }
-keep class com.hai.helium.restore.BootReceiver { *; }
# P9 桌面快捷方式跳板
-keep class com.hai.helium.shortcut.TrampolineActivity { *; }
-keep class com.hai.helium.exec.PackageStateData { *; }
-keep class com.hai.helium.exec.PrivilegedService {
    public <init>(android.content.Context);
    public <init>();
    public *;
}
