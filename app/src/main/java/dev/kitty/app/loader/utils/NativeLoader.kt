package dev.kitty.app.loader.utils

import android.annotation.SuppressLint
import android.os.ParcelFileDescriptor
import dalvik.system.BaseDexClassLoader
import dev.ujhhgtg.dexsql.DexSqlLibrary
import dev.kitty.app.utils.WeLogger
import java.io.File

/** Business JNI loads from business code, retaining its defining ClassLoader ownership. */
object NativeLoader {
    private const val TAG = "NativeLoader"

    private val libraries =
        listOf("androidx.graphics.path", "kitty_native", DexSqlLibrary.LIBRARY_NAME)
    private lateinit var nativeDirectory: File
    private lateinit var publicBootstrapApk: File
    private var loaded = false

    fun configurePayload(
        payloadApk: ParcelFileDescriptor,
        payloadSha256: String,
        nativeDirectory: File,
        bootstrapApk: File,
    ) {
        check(!loaded) { "business native libraries have already loaded" }
        this.nativeDirectory = nativeDirectory
        publicBootstrapApk = bootstrapApk
        ResourcesInjector.configurePayload(payloadApk, payloadSha256)
    }

    fun bootstrapApk(): File = publicBootstrapApk

    @SuppressLint("UnsafeDynamicallyLoadedCode")
    fun init() {
        if (loaded) return
        val owner = NativeLoader::class.java.classLoader as BaseDexClassLoader
        // The payload's native directory is scrubbed right after startup returns, so every business
        // JNI library has to be mapped now, and every lazy loader has to run now as well: a later
        // System.loadLibrary would have to resolve the library file through the scrubbed directory,
        // which throws once that directory disappears with the host process still running.
        for (name in libraries) {
            val library = resolve(File(nativeDirectory, "lib$name.so"))
            // "couldn't find libxxx.so" used to appear intermittently on hardened ROMs with no trace
            // of what the directory looked like; record it so the next occurrence is diagnosable.
            WeLogger.d(
                TAG,
                "loading $name: $library exists=${library.isFile} readable=${library.canRead()} " +
                    "size=${library.length()}",
            )
            if (!library.isFile || !library.canRead()) {
                WeLogger.e(TAG, "missing business library $library; directory: ${nativeDirectory.list()?.joinToString()}")
            }
            require(library.isFile && library.canRead()) { "missing business library: $library" }
            check(File(owner.findLibrary(name)!!).canonicalFile == library.canonicalFile) {
                "business library resolves outside its verified directory: $name"
            }
            System.loadLibrary(name)
        }
        // DexSqlNative's initializer calls DexSqlLibrary.ensureLoaded(); recording the library as
        // loaded keeps the first DexSQL query from calling System.loadLibrary again.
        DexSqlLibrary.load(
            resolve(File(nativeDirectory, "lib${DexSqlLibrary.LIBRARY_NAME}.so"))
        )
        check(DexSqlLibrary.isLoaded) { "dexsql native library did not load" }
        loaded = true
    }

    /**
     * The bootstrap scrubs the extracted copies once the payload has started. Switching accounts
     * re-initializes the payload inside the same host process, and the second initialization then
     * finds a directory whose libraries were renamed to `libX.so.<uuid>.scrub` and fails with
     * "couldn't find libandroidx.graphics.path.so" — the plaintext bytes were never removed, only
     * moved, so putting the file back keeps the same exposure and lets the retry succeed.
     */
    private fun resolve(library: File): File {
        if (library.isFile) return library
        val scrubbed =
            library.parentFile
                ?.listFiles { file ->
                    file.name.startsWith("${library.name}.") && file.name.endsWith(".scrub")
                }
                ?.firstOrNull() ?: return library
        if (scrubbed.renameTo(library)) {
            WeLogger.w(TAG, "restored ${library.name} from ${scrubbed.name}")
        }
        return library
    }

    /**
     * Payload code that needs a business library must not repeat System.loadLibrary; see [init].
     */
    fun requireLoaded(name: String) {
        check(loaded && name in libraries) { "business library is not loaded: $name" }
    }
}
