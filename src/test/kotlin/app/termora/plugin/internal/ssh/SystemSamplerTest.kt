package app.termora.plugin.internal.ssh

import org.junit.jupiter.api.DisplayName
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SystemSamplerTest {
    private fun section(name: String, text: String, exit: Int = 0) =
        "__TERMORA_${name}__\n$text\n__TERMORA_${name}_EXIT__$exit\n"

    private fun output(busy: Long, idle: Long, time: Double, sent: Long = 1000, received: Long = 2000): String =
        section("OS", "Linux") + section("CPU", "cpu $busy 0 0 $idle 0 0 0 0") +
            section("MEM", "MemTotal: 1024 kB\nMemAvailable: 256 kB\nSwapTotal: 512 kB\nSwapFree: 128 kB") +
            section("TIME", "$time 0.00") +
            section("NET", "lo: 999 0 0 0 0 0 0 0 999 0 0 0 0 0 0 0\neth0: $received 0 0 0 0 0 0 0 $sent 0 0 0 0 0 0 0")

    /**
     * 验证首次采样仅记录绝对计数器基线（CPU、网络与历史均为初始空值），同时立即可利用 `MemAvailable` 计算内存与交换区已用量。
     */
    @Test
    @DisplayName("系统采样-首次采样建立基线并立即计算内存已用量")
    fun testFirstSampleInitializesBaselineAndCalculatesUsedMemory() {
        val value = SystemSampler().sample(output(100, 100, 1.0), SystemSnapshot(), 1000)
        assertNull(value.cpu)
        assertNull(value.networks)
        assertTrue(value.history.isEmpty())
        assertEquals(768L * 1024, value.memoryUsed)
        assertEquals(384L * 1024, value.swapUsed)
    }

    /**
     * 验证连续两次采样时结合系统 uptime 时间差正确换算 CPU 占用率与各物理网卡吞吐率，并忽略 `lo` 回环流量。
     */
    @Test
    @DisplayName("系统采样-根据两次计数差值和间隔计算 CPU 与网络速率")
    fun testCalculatesCpuAndNetworkDeltasExcludingLoopback() {
        val sampler = SystemSampler()
        val first = sampler.sample(output(100, 100, 1.0), SystemSnapshot(), 1000)
        val second = sampler.sample(output(150, 250, 3.0, 1400, 2800), first, 3000)
        assertEquals(25, second.cpu)
        assertEquals(listOf(NetworkRate("eth0", 200, 400)), second.networks)
        assertEquals("ready", second.state)
    }

    /**
     * 验证 CPU 历史柱状图队列只保留最近 32 次有效采样；调用 `reset()` 后清空历史并重新从基线采样开始。
     */
    @Test
    @DisplayName("系统采样-历史队列上限 32 条且重置后清空基线")
    fun testRetainsLast32SamplesAndClearsHistoryOnReset() {
        val sampler = SystemSampler()
        var snapshot = SystemSnapshot()
        var busy = 0L
        var idle = 0L
        for (index in 0..40) {
            busy += index
            idle += 100 - index
            snapshot = sampler.sample(output(busy, idle, index.toDouble()), snapshot, index * 1000L)
        }
        assertEquals((9..40).toList(), snapshot.history)
        sampler.reset()
        val reset = sampler.sample(output(5000, 5000, 100.0), SystemSnapshot(), 100_000)
        assertNull(reset.cpu)
        assertTrue(reset.history.isEmpty())
    }

    /**
     * 验证远端网卡累计字节计数发生回绕或归零重计时，当次返回 null 跳过异常点而不输出负数或假零速率。
     */
    @Test
    @DisplayName("系统采样-网络计数器回绕或归零时不产出负速率")
    fun testNetworkCounterResetAvoidsNegativeOrFalseZeroRates() {
        val sampler = SystemSampler()
        val first = sampler.sample(output(100, 100, 1.0), SystemSnapshot(), 1000)
        val reset = sampler.sample(output(150, 150, 2.0, 1, 2), first, 2000)
        assertNull(reset.networks)
        val next = sampler.sample(output(200, 200, 3.0, 101, 202), reset, 3000)
        assertEquals(listOf(NetworkRate("eth0", 100, 200)), next.networks)
    }

    /**
     * 验证磁盘解析按真实块设备及 NFS 等网络文件系统过滤 `overlay`/`tmpfs` 虚拟挂载，并完整保留路径中的空格。
     */
    @Test
    @DisplayName("系统采样-按文件系统类型过滤磁盘并保留含空格挂载路径")
    fun testFiltersFilesystemTypesAndPreservesNetworkMountsAndSpaces() {
        val disks = SystemSampler.parseDisks(
            """
                Filesystem Type 1B-blocks Used Available Use% Mounted on
                /dev/sda1 ext4 1000 910 90 91% /
                server:/data nfs4 2000 500 1500 25% /mnt/shared data
                overlay overlay 1000 910 90 91% /var/lib/containers/merged
                shm tmpfs 64 0 64 0% /dev/shm
                tmpfs tmpfs 100 0 100 0% /run
            """.trimIndent()
        )
        assertEquals(listOf("/", "/mnt/shared data"), disks.map { it.mount })
        assertEquals(91, disks.first().percentage)
    }

    /**
     * 验证挂载分区展示顺序：存在根目录 `/` 时置顶，其余分区按总容量降序、相同容量按挂载路径字典序稳定排列。
     */
    @Test
    @DisplayName("系统采样-存储按根目录优先再按容量降序和路径稳定排序")
    fun testSortsRootDiskFirstThenByCapacityAndMountPath() {
        val disks = SystemSampler.parseDisks(
            """
                Filesystem Type 1B-blocks Used Available Use% Mounted on
                /dev/sdb1 ext4 2000 1500 500 75% /small
                /dev/sdc1 xfs 9000 1000 8000 12% /large
                /dev/sda1 ext4 1000 910 90 91% /
                /dev/sdd1 ext4 2000 100 1900 5% /equal
            """.trimIndent()
        )
        assertEquals(listOf("/", "/large", "/equal", "/small"), disks.map { it.mount })
        val withoutRoot = SystemSampler.parseDisks(
            "Filesystem Type 1B-blocks Used Available Use% Mounted on\n" +
                "/dev/sdb1 ext4 2000 1500 500 75% /small\n/dev/sdc1 xfs 9000 1000 8000 12% /large"
        )
        assertEquals(listOf("/large", "/small"), withoutRoot.map { it.mount })
    }

    /**
     * 验证快采周期未重复拉取 `DF`/`WHO`/`DISKS` 时，状态采样器保留上一次有效详情时间戳、磁盘列表与 Tooltip 原文。
     */
    @Test
    @DisplayName("系统采样-快速采样周期沿用低频详情缓存与时间戳")
    fun testCachesLowFrequencyDetailsBetweenFastSamples() {
        val sampler = SystemSampler()
        val df = "Filesystem Size Used Avail Use% Mounted on\n/dev/sda1 1G 500M 500M 50% /"
        val who = "root  pts/0  2026-10-17 09:18 (192.168.1.1)"
        val first = sampler.sample(
            output(100, 100, 1.0) + section("DF", df) + section("WHO", who) +
                section("DISKS", "Filesystem Type 1B-blocks Used Available Use% Mounted on\n/dev/sda1 ext4 1000 500 500 50% /"),
            SystemSnapshot(),
            1000,
        )
        val next = sampler.sample(output(150, 150, 2.0), first, 2000)
        assertEquals(df, next.df)
        assertEquals(who, next.who)
        assertEquals(1000L, next.detailsAt)
        assertEquals(first.disks, next.disks)
    }

    /**
     * 验证非零退出码分段被丢弃、缺少必要指标时状态标为 `unavailable`，而 `Darwin` 等非 Linux 系统标为 `unsupported`。
     */
    @Test
    @DisplayName("系统采样-过滤非零退出码输出并识别不支持的操作系统")
    fun testRejectsFailedSectionsAndMarksUnsupportedSystems() {
        val sampler = SystemSampler()
        val unsupported = sampler.sample(section("OS", "Darwin"), SystemSnapshot(), 1000)
        assertEquals("unsupported", unsupported.state)
        val failed = sampler.sample(
            section("OS", "Linux") + section("CPU", "permission denied", 1),
            SystemSnapshot(),
            2000,
        )
        assertNull(failed.cpu)
        assertNull(failed.memoryUsed)
        assertNull(failed.networks)
        assertEquals("unavailable", failed.state)
    }

    /**
     * 验证脚本换行符归一化函数与内置 `system-status.sh` 资源均严格采用 LF 换行，防止 Windows 打包引入 CRLF 导致远端 Shell 执行报错。
     */
    @Test
    @DisplayName("系统采样-采集脚本归一化为 LF 换行以免远端执行失败")
    fun testNormalizesShellScriptLineEndingsAndLoadsStatusScriptWithoutCr() {
        assertEquals(
            "export LC_ALL=C\nsection() {\n    echo hi\n}\n",
            normalizeShellScript("export LC_ALL=C\r\nsection() {\r\n    echo hi\r}\r\n"),
        )
        val script = loadSystemStatusScript()
        assertTrue(script.isNotBlank())
        assertTrue("section OS uname -s" in script)
        assertFalse('\r' in script)
    }
}
