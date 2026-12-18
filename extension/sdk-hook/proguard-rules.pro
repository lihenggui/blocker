# Keep libxposed entry point referenced by META-INF/xposed/java_init.list
-keep public class li.mercury.blocker.sdkhook.SdkInitHookModule {
    public <init>();
    public void onPackageReady(io.github.libxposed.api.XposedModuleInterface$PackageReadyParam);
}

# Keep Android manifest components
-keep public class li.mercury.blocker.sdkhook.SdkHookExtensionApplication {
    public <init>();
}
-keep public class li.mercury.blocker.sdkhook.SdkHookBridgeProvider {
    public <init>();
}

# libxposed API is compileOnly and provided at runtime by the Xposed framework
-dontwarn io.github.libxposed.api.**
