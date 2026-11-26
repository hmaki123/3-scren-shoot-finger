# ProGuard / R8 keep rules for threefingershot
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod

# Keep Android application/service/activity/receiver entry points
-keep class com.fasha.threefingershot.ThreeFingerApplication { *; }
-keep class com.fasha.threefingershot.ThreeFingerAccessibilityService { *; }
-keep class com.fasha.threefingershot.InstaPayWatchdogService { *; }
-keep class com.fasha.threefingershot.WatchdogHeartbeatReceiver { *; }
-keep class com.fasha.threefingershot.BootReceiver { *; }
-keep class com.fasha.threefingershot.ThreeFingerTileService { *; }
-keep class com.fasha.threefingershot.screenlens.SmartLensTileService { *; }
-keep class com.fasha.threefingershot.ScreenRecorderService { *; }
-keep class com.fasha.threefingershot.SecretCameraService { *; }
-keep class com.fasha.threefingershot.MainActivity { *; }
-keep class com.fasha.threefingershot.CropScreenshotActivity { *; }
-keep class com.fasha.threefingershot.ScreenRecordPermissionActivity { *; }
-keep class com.fasha.threefingershot.screenlens.SmartLensActivity { *; }
-keep class com.fasha.threefingershot.screenlens.ScreenLensOverlayView { *; }

# Keep custom views referenced in XML layouts
-keep class com.fasha.threefingershot.CropImageView {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}
-keep class com.fasha.threefingershot.ScreenRecordRegionView {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}

# Keep Transsion/OEM optional reflection classes from being warned away
-dontwarn android.os.ServiceManager
-dontwarn android.hardware.input.InputManagerGlobal
-dontwarn android.hardware.input.IInputManager
-dontwarn android.hardware.input.IInputManager$Stub

# Keep Shizuku UserService, AIDL binder entry points & ALL Shizuku API/server binder classes
-keep class com.fasha.threefingershot.ShizukuSetupService { *; }
-keep class com.fasha.threefingershot.ShizukuScriptBuilder { *; }
-keep class com.fasha.threefingershot.ShizukuSetupHelper { *; }
-keep interface com.fasha.threefingershot.IShizukuSetupService { *; }
-keep class com.fasha.threefingershot.IShizukuSetupService** { *; }
-keep class rikka.shizuku.** { *; }
-keep class rikka.sui.** { *; }
-keep class moe.shizuku.** { *; }
-dontwarn rikka.shizuku.**
-dontwarn rikka.sui.**
-dontwarn moe.shizuku.**
