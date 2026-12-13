package app.termora

import app.termora.database.DatabaseManager
import app.termora.plugin.Extension
import app.termora.plugin.ExtensionManager
import app.termora.terminal.color.CustomTheme
import com.formdev.flatlaf.FlatLaf
import com.formdev.flatlaf.extras.FlatAnimatedLafChange
import com.jthemedetecor.OsThemeDetector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import java.util.function.Consumer
import javax.swing.SwingUtilities
import javax.swing.UIManager

interface ThemeChangeExtension : Extension {
    fun onChanged()
}

internal class ThemeManager private constructor() {


    companion object {
        private val log = LoggerFactory.getLogger(ThemeManager::class.java)
        fun getInstance(): ThemeManager {
            return ApplicationScope.forApplicationScope().getOrCreate(ThemeManager::class) { ThemeManager() }
        }
    }

    val appearance by lazy { DatabaseManager.getInstance().appearance }
    private val themeSettings by lazy { DatabaseManager.getInstance().theme }
    private val standardThemes = mapOf(
        "Light" to LightLaf::class.java.name,
        "Dark" to DarkLaf::class.java.name,
        "Dracula" to DraculaLaf::class.java.name,
        "iTerm2 Dark" to iTerm2DarkLaf::class.java.name,
        "Termius Dark" to TermiusDarkLaf::class.java.name,
        "Termius Light" to TermiusLightLaf::class.java.name,
        "Atom One Dark" to AtomOneDarkLaf::class.java.name,
        "Atom One Light" to AtomOneLightLaf::class.java.name,
        "Everforest Dark" to EverforestDarkLaf::class.java.name,
        "Everforest Light" to EverforestLightLaf::class.java.name,
        "Octocat Dark" to OctocatDarkLaf::class.java.name,
        "Octocat Light" to OctocatLightLaf::class.java.name,
        "Night Owl" to NightOwlLaf::class.java.name,
        "Light Owl" to LightOwlLaf::class.java.name,
        "Nord Dark" to NordDarkLaf::class.java.name,
        "Nord Light" to NordLightLaf::class.java.name,
        "GitHub Dark" to GitHubDarkLaf::class.java.name,
        "GitHub Light" to GitHubLightLaf::class.java.name,
        "Novel" to NovelLaf::class.java.name,
        "Aura" to AuraLaf::class.java.name,
        "Cobalt2" to Cobalt2Laf::class.java.name,
        "Ayu Dark" to AyuDarkLaf::class.java.name,
        "Ayu Light" to AyuLightLaf::class.java.name,
        "Homebrew" to HomebrewLaf::class.java.name,
        "Pro" to ProLaf::class.java.name,
        "Chalk" to ChalkLaf::class.java.name,
    )

    val themes: Map<String, String>
        get() = buildMap {
            themeSettings.themes().forEach {
                put(it.name, if (it.dark) DatabaseDarkLaf::class.java.name else DatabaseLightLaf::class.java.name)
            }
            putAll(standardThemes)
        }


    /**
     * 当前的主题
     */
    val theme: String
        get() {
            val themeClass = UIManager.getLookAndFeel().javaClass.name
            if (themeClass == DatabaseLightLaf::class.java.name || themeClass == DatabaseDarkLaf::class.java.name) {
                return themeSettings.activeTheme().name
            }
            for (e in themes.entries) {
                if (e.value == themeClass) {
                    return e.key
                }
            }
            return themeClass
        }


    init {
        swingCoroutineScope.launch(Dispatchers.IO) {
            OsThemeDetector.getDetector().registerListener(object : Consumer<Boolean> {
                override fun accept(isDark: Boolean) {
                    if (!appearance.followSystem) {
                        return
                    }

                    SwingUtilities.invokeLater {
                        if (isDark) {
                            change(appearance.darkTheme)
                        } else {
                            change(appearance.lightTheme)
                        }
                    }
                }
            })
        }
    }


    fun change(classname: String, immediate: Boolean = false) {
        val customTheme = themeSettings.findByName(classname)
        val oldCustomThemeId = themeSettings.activeThemeId
        if (customTheme != null) {
            themeSettings.activeThemeId = customTheme.id
        }
        val themeClassname = themes.getOrDefault(classname, classname)

        if (UIManager.getLookAndFeel().javaClass.name == themeClassname &&
            (customTheme == null || oldCustomThemeId == customTheme.id)
        ) {
            return
        }


        if (immediate) {
            immediateChange(themeClassname)
        } else {
            FlatAnimatedLafChange.showSnapshot()
            immediateChange(themeClassname)
            FlatLaf.updateUI()
            FlatAnimatedLafChange.hideSnapshotWithAnimation()
        }

        ExtensionManager.getInstance().getExtensions(ThemeChangeExtension::class.java)
            .forEach { it.onChanged() }
    }

    fun isThemeNameAvailable(name: String, except: CustomTheme? = null): Boolean {
        if (name.isBlank()) return false
        if (standardThemes.keys.any { it.equals(name, true) }) return false
        return themeSettings.themes().none { it.id != except?.id && it.name.equals(name, true) }
    }

    /** Re-installs the current Look & Feel so database-backed colors are read again. */
    fun reload() {
        val classname = UIManager.getLookAndFeel().javaClass.name
        FlatAnimatedLafChange.showSnapshot()
        immediateChange(classname)
        FlatLaf.updateUI()
        FlatAnimatedLafChange.hideSnapshotWithAnimation()

        ExtensionManager.getInstance().getExtensions(ThemeChangeExtension::class.java)
            .forEach { it.onChanged() }
    }

    private fun immediateChange(classname: String) {
        try {
            UIManager.setLookAndFeel(classname)
        } catch (ex: Exception) {
            log.error(ex.message, ex)
        }
    }


}
