// What libllama's backends can compute on, from ggml's device registry (the backends are inside the library).

package indextranslator.llama

import indextranslator.api.GpuMemory
import indextranslator.llama.capi.ggml_backend_dev_count
import indextranslator.llama.capi.ggml_backend_dev_description
import indextranslator.llama.capi.ggml_backend_dev_get
import indextranslator.llama.capi.ggml_backend_dev_memory
import indextranslator.llama.capi.ggml_backend_dev_name
import indextranslator.llama.capi.ggml_backend_dev_type
import indextranslator.llama.capi.ggml_backend_dev_type.GGML_BACKEND_DEVICE_TYPE_ACCEL
import indextranslator.llama.capi.ggml_backend_dev_type.GGML_BACKEND_DEVICE_TYPE_CPU
import indextranslator.llama.capi.ggml_backend_dev_type.GGML_BACKEND_DEVICE_TYPE_GPU
import indextranslator.llama.capi.ggml_backend_dev_type.GGML_BACKEND_DEVICE_TYPE_IGPU
import indextranslator.llama.capi.ggml_backend_dev_type.GGML_BACKEND_DEVICE_TYPE_META
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import platform.posix.size_tVar

enum class DeviceType {
    Cpu,

    /** A discrete GPU: a model is offloaded to these and to [IntegratedGpu]. */
    Gpu,
    IntegratedGpu,
    Accelerator,
    Meta,
    ;

    val offloads: Boolean get() = this == Gpu || this == IntegratedGpu
}

data class Device(val type: DeviceType, val name: String, val description: String) {
    /** `Vulkan0: AMD Radeon RX 9070 (RADV GFX1201)`. */
    val label: String get() = "$name: $description"
}

object Devices {
    /** Every device the backends found; without one of type [DeviceType.Cpu] nothing can run. */
    fun list(): List<Device> {
        LlamaBackend.init()
        return (0 until ggml_backend_dev_count().toInt()).map { i ->
            val dev = ggml_backend_dev_get(i.toULong())
            val type = when (ggml_backend_dev_type(dev)) {
                GGML_BACKEND_DEVICE_TYPE_CPU -> DeviceType.Cpu
                GGML_BACKEND_DEVICE_TYPE_GPU -> DeviceType.Gpu
                GGML_BACKEND_DEVICE_TYPE_IGPU -> DeviceType.IntegratedGpu
                GGML_BACKEND_DEVICE_TYPE_ACCEL -> DeviceType.Accelerator
                GGML_BACKEND_DEVICE_TYPE_META -> DeviceType.Meta
            }
            Device(
                type,
                ggml_backend_dev_name(dev)?.toKString().orEmpty(),
                ggml_backend_dev_description(dev)?.toKString().orEmpty(),
            )
        }
    }

    /**
     * Free and total memory summed over the devices a model is offloaded to, as the backend reports it for the whole
     * device (not what this process holds); null without one.
     */
    fun gpuMemory(): GpuMemory? {
        LlamaBackend.init()
        var free = 0L
        var total = 0L
        var counted = 0
        for (i in 0 until ggml_backend_dev_count().toInt()) {
            val dev = ggml_backend_dev_get(i.toULong())
            val type = ggml_backend_dev_type(dev)
            if (type != GGML_BACKEND_DEVICE_TYPE_GPU && type != GGML_BACKEND_DEVICE_TYPE_IGPU) continue
            memScoped {
                val deviceFree = alloc<size_tVar>()
                val deviceTotal = alloc<size_tVar>()
                ggml_backend_dev_memory(dev, deviceFree.ptr, deviceTotal.ptr)
                free += deviceFree.value.toLong()
                total += deviceTotal.value.toLong()
            }
            counted++
        }
        return if (counted > 0) GpuMemory(totalBytes = total, freeBytes = free) else null
    }
}
