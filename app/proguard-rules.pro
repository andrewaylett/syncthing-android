# The generated modules load their data with Class.getResourceAsStream, by a path relative to the
# class's own package. R8 cannot see that, so renaming the class would leave nothing at that path.
-keepnames class uk.aylett.syncthing.engine.wasm.SyncthingModule
-keepnames class uk.aylett.syncthing.sqlite.wasm.SqliteModule

# Android does not have System.Logger, but Endive notices that and logs without it.
-dontwarn java.lang.System$Logger
-dontwarn java.lang.System$Logger$Level

# These are only annotations, for tools that run before this.
-dontwarn com.google.errorprone.annotations.**
-dontwarn run.endive.annotations.**
