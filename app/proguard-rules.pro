# Keep Xposed entry and reflection-referenced hooks
-keep class com.elegantgeek.mihomebridge.hooks.** { *; }
-keep class com.elegantgeek.mihomebridge.XposedEntry { *; }
-keep class com.elegantgeek.mihomebridge.core.** { *; }
-keep class com.elegantgeek.mihomebridge.system.** { *; }
-keep class com.elegantgeek.mihomebridge.Prefs { *; }
-keepattributes *Annotation*