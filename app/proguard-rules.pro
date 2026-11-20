# JNI entry points and callbacks are looked up by name from native code.
-keep class com.techbysh.phonebuddy.engine.llamacpp.LlamaNative { *; }
-keep interface com.techbysh.phonebuddy.engine.llamacpp.LlamaNative$ByteSink { *; }
-keep class * implements com.techbysh.phonebuddy.engine.llamacpp.LlamaNative$ByteSink { *; }
-keep class com.techbysh.phonebuddy.core.resources.OpenClProbe { *; }
# LiteRT-LM calls back into its Kotlin classes from JNI.
-keep class com.google.ai.edge.litertlm.** { *; }
-dontwarn com.google.ai.edge.litertlm.**
# SQLCipher JNI.
-keep class net.zetetic.database.** { *; }
