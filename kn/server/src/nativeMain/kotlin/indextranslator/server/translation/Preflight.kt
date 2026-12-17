// What is checked before the server starts, so that a machine the translator cannot run on gets one plain message and an
// exit code instead of a server that answers every request with an error: a CPU backend is there, a GPU with a Vulkan
// driver is there (unless GPU_LAYERS=0), the default model is downloaded. The libraries are linked at build time, so
// there is no "library missing" case; the Bun server's probe in a process of its own (a driver that crashes while it
// is asked for its devices) is not repeated here.

package indextranslator.server.translation

import indextranslator.core.Config
import indextranslator.core.exists
import indextranslator.llama.DeviceType
import indextranslator.llama.Devices
import kotlinx.io.files.Path
import platform.posix.RTLD_LAZY
import platform.posix.dlclose
import platform.posix.dlopen

private const val DRIVERS =
    "for AMD and Intel: mesa-vulkan-drivers on Debian, Ubuntu and Fedora, vulkan-radeon or vulkan-intel on Arch; for NVIDIA: its own driver"
private const val CPU_HINT = "To run on the processor instead, which is much slower, set GPU_LAYERS=0."

/** Every Vulkan program needs the loader. */
private fun vulkanLoaderInstalled(): Boolean {
    val handle = dlopen("libvulkan.so.1", RTLD_LAZY) ?: return false
    dlclose(handle)
    return true
}

internal fun noGpuMessage(vulkanLoader: Boolean): String =
    if (vulkanLoader) {
        "No GPU with a Vulkan driver was found. Install the Vulkan driver for your graphics card ($DRIVERS); " +
            "\"vulkaninfo --summary\" lists what Vulkan sees. $CPU_HINT"
    } else {
        "Vulkan is not installed: the system has no libvulkan.so.1. Install the Vulkan loader (libvulkan1 on Debian and " +
            "Ubuntu, vulkan-loader on Fedora, vulkan-icd-loader on Arch) and the driver for your graphics card ($DRIVERS). $CPU_HINT"
    }

internal fun missingModelMessage(modelsDir: Path, model: ModelSpec): String =
    "The model ${model.id} is not in $modelsDir (${model.file}). ${FETCH_ADVICE.replaceFirstChar { it.uppercase() }}."

/** Why the server cannot work here, as text for the user, or null when it can. */
internal fun preflight(config: Config): String? {
    val devices = Devices.list()
    if (devices.none { it.type == DeviceType.Cpu }) {
        return "The translation engine's processor backend cannot be loaded from libllama."
    }
    if (config.gpuLayers != 0 && devices.none { it.type.offloads }) return noGpuMessage(vulkanLoaderInstalled())
    // Config has made sure the default model is a known one
    val model = Models.default(config.defaultModel)
    return if (Path(config.modelsDir, model.file).exists()) null else missingModelMessage(config.modelsDir, model)
}
