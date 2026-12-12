package app.termora.plugin.internal.rdp

import org.junit.jupiter.api.DisplayName
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RDPSettingsTest {

    /**
     * 验证旧版只带 `desktop` 扩展属性的主机配置在解析后会保留固定分辨率，且连接方式与色深默认取 ActiveX 与 32 位。
     */
    @Test
    @DisplayName("RDP 配置-已有主机保留历史分辨率并默认选用 ActiveX")
    fun testExistingHostsKeepSavedResolutionAndDefaultToActiveX() {
        val settings = RDPSettings.fromExtras(mapOf("desktop" to "1920x1080"))

        assertEquals(RDPResolution(1920, 1080), settings.resolution)
        assertEquals(RDPConnectionMethod.MSTSCAX, settings.connectionMethod)
        assertEquals(32, settings.colorDepth)
        assertEquals(RDPSettings(), RDPSettings.fromExtras(emptyMap()))
    }

    /**
     * 验证从固定分辨率切回自适应分辨率并合并写回 `extras` 后，原有 `desktop` 值被清空且 `.rdp` 输出开启 `dynamic resolution:i:1`。
     */
    @Test
    @DisplayName("RDP 配置-自适应分辨率保存时清除旧桌面尺寸")
    fun testAutomaticResolutionClearsLegacyDesktopOnSave() {
        val old = mapOf("desktop" to "1920x1080")
        val updated = RDPSettings.fromExtras(old).copy(resolution = null)
        val merged = old + updated.toExtras()

        assertNull(RDPSettings.fromExtras(merged).resolution)
        val properties = buildString { updated.appendMstscProperties(this) }.lineSequence().toSet()
        assertTrue("dynamic resolution:i:1" in properties)
        assertFalse(properties.any { it.startsWith("desktopwidth:") || it.startsWith("desktopheight:") })
    }

    /**
     * 验证固定分辨率解析器兼容带空格和乘号 `×` / 大小写 `X` 的粘贴文本，并拦截残缺、越界或溢出尺寸。
     */
    @Test
    @DisplayName("RDP 配置-固定分辨率解析兼容多种格式并拒绝越界尺寸")
    fun testFixedResolutionAcceptsPastedFormatsAndRejectsOutOfRange() {
        assertEquals(RDPResolution(1920, 1080), RDPResolution.parse(" 1920 × 1080 "))
        assertEquals(RDPResolution(200, 8192), RDPResolution.parse("200X8192"))
        assertNull(RDPResolution.parse("1920x"))
        assertNull(RDPResolution.parse("199x1080"))
        assertNull(RDPResolution.parse("1920x8193"))
        assertNull(RDPResolution.parse("9999999999999999999x1080"))
    }

    /**
     * 验证外部 `mstsc.exe` 模式下的显示参数、DPI 缩放、音频及各类设备重定向选项能够无损序列化与反序列化，并生成完整 `.rdp` 属性行。
     */
    @Test
    @DisplayName("RDP 配置-外部连接完整输出显示设置与本地资源重定向属性")
    fun testExternalConnectionWritesDisplayAndResourceProperties() {
        val settings = RDPSettings(
            connectionMethod = RDPConnectionMethod.EXTERNAL,
            resolution = RDPResolution(1920, 1080),
            colorDepth = 24,
            desktopScale = 150,
            smartSizing = true,
            audioMode = 2,
            redirectMicrophone = true,
            redirectClipboard = false,
            redirectPrinters = true,
            redirectDrives = true,
            redirectSmartCards = true,
            bitmapCache = false,
        )

        assertEquals(settings, RDPSettings.fromExtras(settings.toExtras()))
        val properties = buildString { settings.appendMstscProperties(this) }.trimEnd().lines()
        assertEquals(
            listOf(
                "screen mode id:i:1",
                "use multimon:i:0",
                "dynamic resolution:i:0",
                "desktopwidth:i:1920",
                "desktopheight:i:1080",
                "session bpp:i:24",
                "desktopscalefactor:i:150",
                "smart sizing:i:1",
                "audiomode:i:2",
                "audiocapturemode:i:1",
                "redirectclipboard:i:0",
                "redirectprinters:i:1",
                "drivestoredirect:s:*",
                "redirectsmartcards:i:1",
                "bitmapcachepersistenable:i:0",
            ),
            properties,
        )
    }
}
