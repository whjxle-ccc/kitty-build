package dev.kitty.app.loader.utils

import android.annotation.SuppressLint
import android.os.ParcelFileDescriptor
import dalvik.system.BaseDexClassLoader
import dev.ujhhgtg.dexsql.DexSqlLibrary
import dev.kitty.app.utils.WeLogger
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.ZipInputStream

/** Business JNI loads from business code, retaining its defining ClassLoader ownership. */
object NativeLoader {
    private const val TAG = "NativeLoader"

    private val libraries =
        listOf("androidx.graphics.path", "kitty_native", DexSqlLibrary.LIBRARY_NAME)
    private lateinit var nativeDirectory: File
    private lateinit var publicBootstrapApk: File

    /** Our own handle on the payload APK, so a missing library can be re-extracted later. */
    private lateinit var payloadSource: ParcelFileDescriptor
    private var loaded = false

    fun configurePayload(
        payloadApk: ParcelFileDescriptor,
        payloadSha256: String,
        nativeDirectory: File,
        bootstrapApk: File,
    ) {
        check(!loaded) { "business native libraries have already loaded" }
        this.nativeDirectory = nativeDirectory
        payloadSource = payloadApk.dup()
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
            val library = require(File(nativeDirectory, "lib$name.so"))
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
        DexSqlLibrary.load(require(File(nativeDirectory, "lib${DexSqlLibrary.LIBRARY_NAME}.so")))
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
     * Makes sure [library] exists before `System.loadLibrary` looks it up.
     *
     * The extracted directory is transient: the payload may be initialized twice in one host process
     * (switching accounts does that), and a directory left by an earlier run can be swept or scrubbed
     * under us. The payload APK the libraries came from stays open for the whole process, so a missing
     * file is re-extracted instead of failing startup with `couldn't find "libandroidx.graphics.path.so"`.
     */
    private fun require(library: File): File {
        if (library.isFile && library.canRead()) return library
        restoreScrubbed(library)
        if (library.isFile && library.canRead()) return library
        extractFromPayload(library)
        check(library.isFile && library.canRead()) {
            "missing business library: $library (directory: ${nativeDirectory.list()?.joinToString()})"
        }
        return library
    }

    /** An earlier build scrubbed the copies by renaming them; put such a file back. */
    private fun restoreScrubbed(library: File) {
        val scrubbed =
            library.parentFile
                ?.listFiles { file ->
                    file.name.startsWith("${library.name}.") && file.name.endsWith(".scrub")
                }
                ?.firstOrNull() ?: return
        if (scrubbed.renameTo(library)) {
            WeLogger.w(TAG, "restored ${library.name} from ${scrubbed.name}")
        }
    }

    private fun extractFromPayload(library: File) {
        val wifi = library.name
        runCatching {
                val source = payloadSource.dup()
                source.use { descriptor ->
                    FileInputStream(descriptor.fileDescriptor).use { input ->
                        ZipInputStream(BufferedInputStream(input)).use { zip ->
                            while (true) {
                                val entry = zip.nextEntry ?: break
                                if (!entry.name.startsWith("lib/") || !entry.name.endsWith("/$wifi"))
                                    continue
                                library.parentFile?.mkdirs()
                                FileOutputStream(library).use { output ->
                                    zip.copyTo(output)
                                    // dlopen reads right after this; a hardened ROM otherwise hands it
                                    // a short mapping.
                                    output.fd.sync()
                                }
                                library.setReadable(true, true)
                                library.setExecutable(true, true)
                                library.setWritable(false, false)
                                WeLogger.w(TAG, "re-extracted $wifi from the payload APK")
                                return
                            }
                        }
                    }
                }
            }
            .onFailure { WeLogger.e(TAG, "cannot re-extract $wifi from the payload", it) }
    }

    /**
     * Payload code that needs a business library must not repeat System.loadLibrary; see [init].
     */
    fun requireLoaded(name: String) {
        check(loaded && name in libraries) { "business library is not loaded: $name" }
    }
}
