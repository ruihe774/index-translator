package indextranslator.gradle

import org.gradle.api.Project
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import org.jetbrains.kotlin.konan.target.KonanTarget
import java.io.File
import javax.inject.Inject

/**
 * The native libraries of the repository's vendor directory, as scripts/zigbuild_*.ts leave them: the build for this
 * machine in `vendor/<name>`, one for another target in `vendor/<name>-<triple>` (zigbuild_tools.ts `targetDirectory`).
 * Headers sit in `<dir>/include`, the same for every target, so cinterop takes this machine's when a target has none.
 */
abstract class Vendor @Inject constructor(private val project: Project) {
    private val root: File = project.rootProject.file(
        project.providers.gradleProperty("vendorDir").getOrElse("../vendor"),
    )

    private val kotlin get() = project.extensions.getByType(KotlinMultiplatformExtension::class.java)

    /** The directory of `name` built for `target`. */
    fun directory(name: String, target: KonanTarget): File {
        val triple = triple(target)
        return if (triple == hostTriple) root.resolve(name) else root.resolve("$name-$triple")
    }

    /** Where `name`'s headers are for `target`: its own build's, else this machine's (headers do not differ). */
    fun include(name: String, target: KonanTarget): File =
        directory(name, target).resolve("include").takeIf { it.isDirectory } ?: root.resolve(name).resolve("include")

    /**
     * A cinterop named `def` (src/nativeInterop/cinterop/<def>.def) for every target's main compilation, with the
     * headers of each of `libraries`.
     */
    fun cinterop(def: String, vararg libraries: String) {
        kotlin.targets.withType(KotlinNativeTarget::class.java).configureEach {
            val target = konanTarget
            compilations.getByName("main").cinterops.create(def) {
                libraries.forEach { includeDirs(include(it, target)) }
            }
        }
    }

    /**
     * Links every binary of this module (executables and test binaries) against `file` (`libllama.so`,
     * `libopus.so.0`) of the vendored `name`, found at run time through RUNPATH. Kotlin/Native's sysroot has an older
     * glibc than the one Zig built the libraries against (`exp@GLIBC_2.29`), so what they need of it is left to the
     * system's at run time.
     */
    fun link(name: String) = link(name, checkNotNull(LIBRARIES[name]) { "no vendored library \"$name\"" })

    /** Links against every library of the vendor directory: the server's executable uses all the engines. */
    fun linkAll() = LIBRARIES.keys.forEach(::link)

    private fun link(name: String, file: String) {
        kotlin.targets.withType(KotlinNativeTarget::class.java).configureEach {
            val dir = directory(name, konanTarget).absolutePath
            binaries.configureEach {
                linkerOpts("-L$dir", "-l:$file", "-rpath", dir, "--allow-shlib-undefined")
            }
        }
    }

    private companion object {
        /** The shared library each vendor directory holds, as zigbuild_*.ts name it. */
        val LIBRARIES = mapOf(
            "llama.cpp" to "libllama.so",
            "sat" to "libsat.so",
            "soxr" to "libsoxr.so.0",
            "audio.cpp" to "libaudiocpp.so",
            "opus" to "libopus.so.0",
        )

        val hostTriple: String = when (val arch = System.getProperty("os.arch")) {
            "amd64", "x86_64" -> "x86_64-linux-gnu"
            "aarch64", "arm64" -> "aarch64-linux-gnu"
            else -> "$arch-unknown"
        }

        fun triple(target: KonanTarget): String = when (target) {
            KonanTarget.LINUX_X64 -> "x86_64-linux-gnu"
            KonanTarget.LINUX_ARM64 -> "aarch64-linux-gnu"
            else -> error("no vendored libraries for $target")
        }
    }
}
