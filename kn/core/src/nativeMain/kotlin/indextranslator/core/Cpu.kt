// How many CPU threads inference uses. llama.cpp (and libsat) give every thread an equal share of each matrix product
// and wait for the slowest, so on a hybrid processor a thread on an efficiency core holds back all the others: the
// count stays on the performance cores, and at most eight, past which a matrix product stops scaling.

package indextranslator.core

import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readString
import platform.posix._SC_NPROCESSORS_ONLN
import platform.posix.sysconf

const val MAX_AUTO_THREADS = 8

/** A core is a big one when its capacity is at least this fraction of the largest (Arm's mid cores count). */
private const val BIG_CAPACITY = 0.75

/** `0-3,8,10-11` as the CPUs it lists, as Linux writes a set of CPUs. */
fun parseCpuList(text: String): List<Int> = text.split(',').flatMap { part ->
    val bounds = part.trim().split('-')
    val first = bounds[0].toIntOrNull()
    val last = bounds.getOrNull(1)?.toIntOrNull() ?: first
    if (first == null || last == null) emptyList() else (first..last).toList()
}

private val CPU_DIR = Regex("""^cpu(\d+)$""")

private fun readText(path: Path): String? = try {
    SystemFileSystem.source(path).buffered().use { it.readString().trim() }
} catch (_: Exception) {
    null
}

/**
 * Physical cores of the performance class, from `sysDevices` (`/sys/devices`); null where that cannot be told. The
 * big CPUs are Intel's `cpu_core/cpus` (P-cores), else those whose `cpu_capacity` is within 3/4 of the largest, else
 * all; a core's hyperthreads (one `thread_siblings_list`) count once.
 */
fun performanceCores(sysDevices: Path = Path("/sys/devices")): Int? {
    val cpuDir = Path(sysDevices, "system", "cpu")
    val online = readText(Path(cpuDir, "online"))?.let(::parseCpuList)
        ?: runCatching {
            SystemFileSystem.list(cpuDir).mapNotNull { CPU_DIR.matchEntire(it.name)?.groupValues?.get(1)?.toInt() }
        }.getOrNull()
        ?: return null
    if (online.isEmpty()) return null

    val pCores = readText(Path(sysDevices, "cpu_core", "cpus"))?.let { parseCpuList(it).toSet() }
    val big = if (pCores != null) {
        online.filter { it in pCores }
    } else {
        val capacity = online.associateWith { readText(Path(cpuDir, "cpu$it", "cpu_capacity"))?.toDoubleOrNull() }
        val known = capacity.values.filterNotNull().filter { it > 0 }
        if (known.size == online.size && known.min() < known.max()) {
            online.filter { capacity.getValue(it)!! >= known.max() * BIG_CAPACITY }
        } else {
            online
        }
    }
    if (big.isEmpty()) return null
    return big.map { readText(Path(cpuDir, "cpu$it", "topology", "thread_siblings_list")) ?: "cpu$it" }.toSet().size
}

/** A CPU quota of `quota` µs every `period` µs as the CPUs it amounts to, rounded up; null when there is none (`max`, -1). */
fun cpuQuota(quota: Long?, period: Long?): Int? =
    if (quota == null || period == null || quota <= 0 || period <= 0) null else ((quota + period - 1) / period).toInt()

/** The CPUs in this process's affinity mask (`Cpus_allowed_list` of `<procSelf>/status`); null where it cannot be read. */
fun affinityCpus(procSelf: Path = Path("/proc/self")): Int? = readText(Path(procSelf, "status"))?.lineSequence()
    ?.firstOrNull { it.startsWith("Cpus_allowed_list:") }
    ?.let { parseCpuList(it.substringAfter(':')).size }
    ?.takeIf { it > 0 }

/**
 * The tightest CPU quota of this process's cgroup and its ancestors (a container's limit sits on one of them): v2's
 * `cpu.max`, v1's `cpu.cfs_quota_us` / `cpu.cfs_period_us`; null when none is set or none can be read.
 */
fun cgroupCpus(procSelf: Path = Path("/proc/self"), cgroupRoot: Path = Path("/sys/fs/cgroup")): Int? {
    val memberships = readText(Path(procSelf, "cgroup"))?.lines() ?: return null
    return memberships.flatMap { line ->
        val fields = line.split(':', limit = 3)
        if (fields.size != 3) return@flatMap emptyList()
        val (_, controllers, path) = fields
        val parts = path.split('/').filter { it.isNotEmpty() }
        // The cgroup itself, then each ancestor up to the root
        (parts.size downTo 0).mapNotNull { depth ->
            val dirs = parts.take(depth)
            when {
                // v2: one hierarchy, no controller list
                controllers.isEmpty() -> readText(Path(cgroupRoot, *dirs.toTypedArray(), "cpu.max"))
                    ?.split(' ')
                    ?.let { cpuQuota(it[0].toLongOrNull(), it.getOrNull(1)?.toLongOrNull()) }

                "cpu" in controllers.split(',') -> {
                    val dir = Path(cgroupRoot, controllers, *dirs.toTypedArray())
                    cpuQuota(
                        readText(Path(dir, "cpu.cfs_quota_us"))?.toLongOrNull(),
                        readText(Path(dir, "cpu.cfs_period_us"))?.toLongOrNull(),
                    )
                }

                else -> null
            }
        }
    }.minOrNull()
}

/**
 * The CPUs this process may use: the online ones, less those outside its affinity mask (`taskset`) and beyond its
 * cgroup's quota (a container's `--cpus`). The same number as Bun's `navigator.hardwareConcurrency`.
 */
fun availableCpus(): Int = listOfNotNull(sysconf(_SC_NPROCESSORS_ONLN).toInt(), affinityCpus(), cgroupCpus())
    .min()
    .coerceAtLeast(1)

/** The performance cores, but never more than the CPUs this process may use or eight; without them, two CPUs a core. */
fun autoThreads(performance: Int?, logical: Int): Int = ((performance ?: (logical / 2)).coerceAtMost(logical))
    .coerceAtMost(MAX_AUTO_THREADS).coerceAtLeast(1)

private val detectedCores: Int? by lazy { performanceCores() }
private val detectedCpus: Int by lazy { availableCpus() }

/** `configured` threads, or when that is 0 the automatic count. */
fun inferenceThreads(configured: Int): Int =
    if (configured > 0) configured else autoThreads(detectedCores, detectedCpus)
