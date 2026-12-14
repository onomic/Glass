# Preserve shared protocol types & enum names persisted in SharedPreferences
-keep class app.glass.protocol.** { *; }
-keep enum app.glass.** { *; }

# Preserve Shizuku AIDL interfaces, Binder stubs, and UserService reflection constructors
-keep class app.glass.sender.shizuku.IGlassShellService { *; }
-keep class app.glass.sender.shizuku.IGlassShellService$* { *; }
-keep public class app.glass.sender.shizuku.GlassShellDisplayService {
    public <init>(android.content.Context);
    public <init>();
    public *;
}
-keep public class * extends app.glass.sender.shizuku.IGlassShellService$Stub { *; }
-keep class rikka.shizuku.** { *; }
-keep class moe.shizuku.** { *; }
-dontwarn rikka.shizuku.**
-dontwarn moe.shizuku.**
