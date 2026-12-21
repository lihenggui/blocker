# The hidden-API stubs under src/main/java/android/ stand in for framework classes at compile time.
# At run time the framework's own classes win, so each stub must keep its exact name and members:
# a renamed or stripped stub would leave Blocker's subclasses, such as the uninstall status receiver
# that extends IIntentSender.Stub, and its calls bound to a class the framework does not have. One
# rule for the whole namespace keeps stubs added later too.
-keep class android.** { *; }
# The app-ops stub uses the framework's internal package.
-keep class com.android.internal.app.IAppOpsService { *; }
-keep class com.android.internal.app.IAppOpsService$Stub { *; }

# Shizuku loads its user service by name and looks up both constructors by reflection.
-keep class com.merxury.blocker.core.privileged.shizuku.ShizukuPrivilegedService { public <init>(...); }
# app_process launches the su-elevated root helper by class name and main(String[]).
-keep class com.merxury.blocker.core.privileged.shizuku.ShizukuSuRootMain { public static void main(java.lang.String[]); }
# The service finds each call's CREATOR by reflection.
-keepclassmembers class * implements com.merxury.blocker.core.privileged.PrivilegedCall { public static final ** CREATOR; }
