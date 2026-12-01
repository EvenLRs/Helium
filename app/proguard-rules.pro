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
