# Keep AIDL interfaces, Stub/Proxy, and Parcelables
-keep class com.snapswitch.ISwitcherService { *; }
-keep class com.snapswitch.ISwitcherService$* { *; }
-keep class com.snapswitch.RecentTaskInfo { *; }
-keepclassmembers class com.snapswitch.RecentTaskInfo {
    public static final android.os.Parcelable$Creator CREATOR;
}

# Keep Shizuku UserService (instantiated via reflection by Shizuku server)
-keep class com.snapswitch.shizuku.SwitcherUserService {
    public <init>();
    public <init>(android.content.Context);
    *;
}

# Keep Shizuku & HiddenApiBypass runtime classes
-keep class rikka.shizuku.** { *; }
-keep class moe.shizuku.** { *; }
-keep class org.lsposed.hiddenapibypass.** { *; }

# Keep Android components declared in AndroidManifest
-keep class com.snapswitch.SnapSwitchApp { *; }
-keep class com.snapswitch.service.SnapSwitchAccessibilityService { *; }
-keep class com.snapswitch.service.KeepAliveService { *; }
-keep class com.snapswitch.ui.MainActivity { *; }

# Suppress harmless warnings from hidden API reflection
-dontwarn android.app.IActivityTaskManager
-dontwarn android.app.IActivityManager
-dontwarn android.app.ActivityTaskManager
-dontwarn android.view.IWindowManager
-dontwarn android.view.IWindowManager$Stub
-dontwarn android.os.ServiceManager
-dontwarn android.os.SystemProperties
-dontwarn android.content.pm.ParceledListSlice
-dontwarn android.window.TaskSnapshot
-dontwarn android.graphics.GraphicBuffer
-dontwarn sun.misc.Unsafe
