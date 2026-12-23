# The generated module loads SqliteModule.meta with Class.getResourceAsStream, a path relative to the
# class's own package. R8 can't see that, so renaming or repackaging the class would leave the lookup
# pointing at nothing. Everything else is linked statically, and R8 can trace it.
-keepnames class uk.aylett.syncthing.sqlite.wasm.SqliteModule
