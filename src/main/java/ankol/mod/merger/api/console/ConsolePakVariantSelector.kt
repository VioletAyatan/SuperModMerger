package ankol.mod.merger.api.console

import ankol.mod.merger.api.PakVariantSelector
import ankol.mod.merger.core.PakVariant
import ankol.mod.merger.tools.ConsoleColorPrinter
import ankol.mod.merger.tools.Localizations.t

/**
 * 控制台实现：列出同一 MOD 里互相重叠的几个 pak，让用户选一个，或者全部使用
 */
object ConsolePakVariantSelector : PakVariantSelector {

    private const val MAX_LISTED_PATHS = 5

    override fun choose(modName: String, variants: List<PakVariant>, overlappingPaths: List<String>): Int? {
        ConsoleColorPrinter.blue("=".repeat(75))
        ConsoleColorPrinter.warning(t("PAK_VARIANT_TITLE", modName, variants.size, overlappingPaths.size))
        for (path in overlappingPaths.take(MAX_LISTED_PATHS)) {
            ConsoleColorPrinter.cyan("  - {}", path)
        }
        if (overlappingPaths.size > MAX_LISTED_PATHS) {
            ConsoleColorPrinter.cyan(t("PAK_VARIANT_MORE_PATHS", overlappingPaths.size - MAX_LISTED_PATHS))
        }
        ConsoleColorPrinter.bold(t("PAK_VARIANT_CHOOSE"))
        for ((i, variant) in variants.withIndex()) {
            val name = variant.displayName.ifEmpty { t("PAK_VARIANT_ROOT") }
            ConsoleColorPrinter.cyan(t("PAK_VARIANT_OPTION", i + 1, name, variant.files.size))
        }
        val useAll = variants.size + 1
        ConsoleColorPrinter.cyan(t("PAK_VARIANT_OPTION_ALL", useAll))
        ConsoleColorPrinter.blue("=".repeat(75))
        while (true) {
            val choice = readln().trim().toIntOrNull()
            when {
                choice == useAll -> {
                    ConsoleColorPrinter.cyan(t("PAK_VARIANT_CHOSE_ALL", modName))
                    return null
                }

                choice != null && choice in 1..variants.size -> {
                    val name = variants[choice - 1].displayName.ifEmpty { t("PAK_VARIANT_ROOT") }
                    ConsoleColorPrinter.cyan(t("PAK_VARIANT_CHOSE", modName, name))
                    return choice - 1
                }

                else -> ConsoleColorPrinter.warning(t("ASSET_INVALID_INPUT_PLEASE_ENTER_NUMBER", 1, useAll))
            }
        }
    }
}
