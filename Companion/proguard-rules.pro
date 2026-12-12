-keep class app.glass.protocol.** { *; }
-keep public class app.glass.sender.shizuku.GlassShellDisplayService {
    public <init>(android.content.Context);
    public <init>();
}
-keep public class * extends app.glass.sender.shizuku.IGlassShellService$Stub { *; }
