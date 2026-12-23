# Sol Next 9.0.1 — Production R8 / ProGuard Keep Rules

-keepattributes SourceFile,LineNumberTable,*Annotation*,Signature,InnerClasses,EnclosingMethod

# 1. JNI Native Kernel (`libsol_kernel.so` Rust 2024 bridge)
-keep class ai.sol.next.kernel.SolNativeKernel { *; }
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# 2. Android 16 Background Shell Helper (`app_process` entry point & AIDL Binder)
-keep class ai.sol.next.bg.SolBgHelperMain {
    public static void main(java.lang.String[]);
}
-keep class ai.sol.next.bg.SolBgHelperMain$** { *; }
-keep class ai.sol.next.bg.ISolBgShell { *; }
-keep class ai.sol.next.bg.ISolBgShell$** { *; }
-keep class ai.sol.next.bg.SolBgShellService { *; }
-keep class ai.sol.next.bg.SolHelperProvider { *; }
-keep class ai.sol.next.bg.SolBgHandoff { *; }
-keep class ai.sol.next.bg.SolShizukuBootstrapService { *; }
-keep class ai.sol.next.bg.ISolShizukuBootstrap { *; }
-keep class ai.sol.next.bg.ISolShizukuBootstrap$** { *; }
-keep class rikka.shizuku.** { *; }
-dontwarn rikka.shizuku.**

# 3. Android Manifest Components
-keep public class * extends android.app.Application
-keep public class * extends android.app.Activity
-keep public class * extends android.app.Service
-keep public class * extends android.content.BroadcastReceiver
-keep public class * extends android.content.ContentProvider
-keep public class * extends android.appwidget.AppWidgetProvider
-keep public class * extends android.service.quicksettings.TileService
-keep public class * extends android.accessibilityservice.AccessibilityService
-keep public class * extends android.telecom.InCallService
-keep public class * extends android.service.notification.NotificationListenerService

# 4. Kotlinx Serialization (`@Serializable`, `Companion`, `$$serializer`)
-keepattributes RuntimeVisibleAnnotations,AnnotationDefault
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class ai.sol.next.**$$serializer { *; }
-keepclassmembers class ai.sol.next.** {
    *** Companion;
}
-keepclasseswithmembers class ai.sol.next.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-if @kotlinx.serialization.Serializable class **
-keepclassmembers class <1> {
    static <1>$Companion Companion;
}
-if @kotlinx.serialization.Serializable class **
-keep class <1>$Companion {
    kotlinx.serialization.KSerializer serializer(...);
}

# 5. Kotlin Coroutines & Compose Runtime
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}
-keepclassmembers class kotlinx.coroutines.** {
    volatile <fields>;
}

# 6. OkHttp / Okio / ML Kit / Android Hidden Platform Reflection
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn android.net.http.**
-dontwarn com.google.mlkit.**
-dontwarn com.google.android.gms.**

# 7. Standard ONNX Runtime Android JNI Bridge (powers Self-Developed Rust SenseVoice-Small Pro)
-keep class ai.onnxruntime.** { *; }
-dontwarn ai.onnxruntime.**
-keep interface kotlin.jvm.functions.Function1 { *; }

# 8. Singularity Frontier Engines & Serialization Models (prevent aggressive R8 register/serializer mangling)
-keep class ai.sol.next.core.agent.** { *; }
-keep class ai.sol.next.core.frontier.** { *; }
-keep class ai.sol.next.core.memory.** { *; }
-keep class ai.sol.next.core.plugins.** { *; }
-keep class ai.sol.next.core.rsi.** { *; }
-keep class ai.sol.next.core.chat.** { *; }
-keep class ai.sol.next.core.v2.** { *; }
-keep class ai.sol.next.core.hyper.** { *; }
-keep class ai.sol.next.vision.** { *; }
-keep class ai.sol.next.interaction.** { *; }
-keep class ai.sol.next.superapp.** { *; }
-keep class ai.sol.next.bg.SolMultiVirtualScreenPool$** { *; }
-keep class ai.sol.next.os.SolDeviceAdminReceiver { *; }
-keep class ai.sol.next.os.SolHyperExecBridge$** { *; }
-keep class ai.sol.next.bridge.SolSkillJitCompiler$** { *; }
