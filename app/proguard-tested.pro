# Only used when testing the release build, and never in a release.
#
# The tests share these with the app, and use parts of them that the app itself does not. They are
# still renamed, so that anything looked up by name goes wrong here just as it would in a release.
# The translated WASM is left out, and so is treated exactly as in a release.
-keep,allowobfuscation class !uk.aylett.syncthing.**.wasm.**,uk.aylett.syncthing.** { *; }
-keep,allowobfuscation class kotlin.** { *; }
-keep,allowobfuscation class kotlinx.coroutines.** { *; }
-keep,allowobfuscation class androidx.concurrent.** { *; }
-keep,allowobfuscation class androidx.core.** { *; }
-keep,allowobfuscation class androidx.lifecycle.** { *; }
-keep,allowobfuscation class androidx.room.** { *; }
-keep,allowobfuscation class androidx.sqlite.** { *; }
-keep,allowobfuscation class androidx.startup.** { *; }
-keep,allowobfuscation class androidx.tracing.** { *; }
-keep,allowobfuscation class androidx.work.** { *; }
-keep,allowobfuscation class com.google.common.util.concurrent.** { *; }

# Kotlin wraps suspending calls with a method here, which R8 replaces with its own. It does not then
# tell the tests what it renamed that to, so the name has to stay as it is.
-keep class kotlin.coroutines.jvm.internal.TailCallAsyncStackTraceEntryKt { *; }
