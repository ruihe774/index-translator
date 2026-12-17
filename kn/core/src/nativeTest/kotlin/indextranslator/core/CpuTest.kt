package indextranslator.core

import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.writeString
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.uuid.Uuid

class CpuTest {
    private val root = Path("/tmp", "cpu-test-${Uuid.random()}")

    private fun put(text: String, vararg parts: String) {
        val path = Path(root, *parts)
        SystemFileSystem.createDirectories(path.parent!!)
        SystemFileSystem.sink(path).buffered().use { it.writeString(text) }
    }

    @Test
    fun a_quota_is_rounded_up_to_whole_cpus() {
        assertEquals(2, cpuQuota(150_000, 100_000))
        assertEquals(1, cpuQuota(50_000, 100_000))
        assertNull(cpuQuota(-1, 100_000))
        assertNull(cpuQuota(null, 100_000))
    }

    @Test
    fun the_affinity_mask_is_counted() {
        put("Name:\tx\nCpus_allowed:\tff\nCpus_allowed_list:\t0-3,8\n", "proc", "status")
        assertEquals(5, affinityCpus(Path(root, "proc")))
        assertNull(affinityCpus(Path(root, "nowhere")))
    }

    @Test
    fun the_tightest_v2_quota_of_the_cgroup_and_its_ancestors_counts() {
        put("0::/user.slice/app.scope\n", "proc", "cgroup")
        put("max 100000\n", "cg", "user.slice", "app.scope", "cpu.max")
        put("300000 100000\n", "cg", "user.slice", "cpu.max")
        assertEquals(3, cgroupCpus(Path(root, "proc"), Path(root, "cg")))
    }

    @Test
    fun a_v2_cgroup_without_a_quota_has_no_limit() {
        put("0::/\n", "proc", "cgroup")
        put("max 100000\n", "cg", "cpu.max")
        assertNull(cgroupCpus(Path(root, "proc"), Path(root, "cg")))
    }

    @Test
    fun a_v1_cpu_controller_quota_counts() {
        put("12:memory:/docker/abc\n4:cpu,cpuacct:/docker/abc\n", "proc", "cgroup")
        put("250000\n", "cg", "cpu,cpuacct", "docker", "abc", "cpu.cfs_quota_us")
        put("100000\n", "cg", "cpu,cpuacct", "docker", "abc", "cpu.cfs_period_us")
        assertEquals(3, cgroupCpus(Path(root, "proc"), Path(root, "cg")))
    }
}
