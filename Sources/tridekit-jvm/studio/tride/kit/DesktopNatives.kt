/**
 * The one native library of TrideKit on the desktop: Filament's JNI and the Tride core, linked
 * together per OS (`tools/vendor/filament/build-desktop.sh`) and loaded once per process before Filament or the
 * core is touched.
 *
 * Public API (internal): `DesktopNatives.SHIPPED`, `DesktopNatives.platform` (`windows-x64` / `macos-arm64` /
 * `null`), `DesktopNatives.available()`, `DesktopNatives.load()` → the library file.
 *
 * Non-obvious constraints:
 *   - Where the library comes from, in order: the system property `ws.tride.filament.library` (an app that
 *     ships it itself), else the runtime jar of this OS (`tride/natives/<platform>/<file>` on the classpath),
 *     extracted once into a folder named by its SHA-256 under the user's cache, so two versions never mix. Two
 *     processes may extract at once: a move Windows refuses (the other one has the file loaded) keeps a file of the
 *     same bytes; no `.part` file stays; an I/O failure is the `IllegalStateException` of `load()`.
 *   - Filament's Java API loads the same file (system property `ws.tride.filament.library`,
 *     patches-desktop/java-desktop-platform.patch), JNA the core (`uniffi.component.tride.libraryOverride`).
 */
package studio.tride.kit

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

internal object DesktopNatives {
    /** The platforms TrideKit for desktop ships a library for. */
    val SHIPPED: List<String> = listOf("windows-x64", "macos-arm64")

    private const val FILAMENT_PROPERTY = "ws.tride.filament.library"
    private const val CORE_PROPERTY = "uniffi.component.tride.libraryOverride"

    /** This JVM's platform when TrideKit ships one for it. */
    val platform: String? by lazy {
        val os = System.getProperty("os.name").orEmpty().lowercase()
        val arch = System.getProperty("os.arch").orEmpty().lowercase()
        when {
            os.startsWith("windows") && (arch == "amd64" || arch == "x86_64") -> "windows-x64"
            (os.startsWith("mac") || os.contains("darwin")) && (arch == "aarch64" || arch == "arm64") -> "macos-arm64"
            else -> null
        }
    }

    private fun fileName(platform: String): String = if (platform.startsWith("windows")) "tride-desktop.dll" else "libtride-desktop.dylib"

    @Volatile private var loaded: File? = null

    /** The library can be loaded: named by the system property, or in this platform's runtime jar (nothing loaded). */
    fun available(): Boolean {
        System.getProperty(FILAMENT_PROPERTY)?.let { return File(it).isFile }
        val p = platform ?: return false
        return DesktopNatives::class.java.classLoader.getResource("tride/natives/$p/${fileName(p)}") != null
    }

    /** Loads the library once (any thread); throws `IllegalStateException` with the reason when it cannot. */
    @Synchronized
    fun load(): File {
        loaded?.let { return it }
        val file = System.getProperty(FILAMENT_PROPERTY)?.let(::File) ?: extract()
        check(file.isFile) { "the Tride native library is not at $file" }
        System.setProperty(FILAMENT_PROPERTY, file.absolutePath)
        System.setProperty(CORE_PROPERTY, file.absolutePath)
        System.load(file.absolutePath)
        loaded = file
        return file
    }

    private fun extract(): File {
        val p = platform ?: error(
            "TrideKit for desktop ships ${SHIPPED.joinToString()}; this is ${System.getProperty("os.name")} ${System.getProperty("os.arch")}",
        )
        val name = fileName(p)
        val resource = "tride/natives/$p/$name"
        val bytes = DesktopNatives::class.java.classLoader.getResourceAsStream(resource)?.use { it.readBytes() }
            ?: error("the runtime jar of $p is not on the classpath (no $resource): add ws.tride:tridekit-jvm-runtime-$p")
        val digest = sha256(bytes)
        return layOut(bytes, digest, File(File(cacheRoot(), "tridekit/${digest.take(16)}"), name))
    }

    /**
     * [bytes] (SHA-256 [digest]) at [file], unless a file of their size is there already; [move] is the atomic
     * replace (a parameter for the tests).
     */
    internal fun layOut(bytes: ByteArray, digest: String, file: File, move: (File, File) -> Unit = ::replaceAtomically): File {
        if (file.isFile && file.length() == bytes.size.toLong()) return file
        try {
            file.parentFile.mkdirs()
            val tmp = File.createTempFile("tride", ".part", file.parentFile)
            try {
                tmp.writeBytes(bytes)
                try {
                    // Another process may extract the same library at once: the move is atomic, either copy is the same.
                    move(tmp, file)
                } catch (e: IOException) {
                    // Windows refuses to replace a library another process has loaded: its bytes are these, keep it.
                    if (!(file.isFile && file.length() == bytes.size.toLong() && sha256(file.readBytes()) == digest)) throw e
                }
            } finally {
                tmp.delete()
            }
        } catch (e: IOException) {
            throw IllegalStateException("the Tride native library could not be extracted to $file: ${e.message ?: e}", e)
        }
        return file
    }

    private fun replaceAtomically(from: File, to: File) {
        Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    internal fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun cacheRoot(): File {
        val home = System.getProperty("user.home")
        return when {
            platform?.startsWith("windows") == true -> File(System.getenv("LOCALAPPDATA") ?: "$home/AppData/Local")
            platform?.startsWith("macos") == true -> File(home, "Library/Caches")
            else -> File(System.getProperty("java.io.tmpdir"))
        }
    }
}
