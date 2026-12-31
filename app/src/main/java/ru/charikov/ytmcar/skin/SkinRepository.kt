package ru.charikov.ytmcar.skin

import android.graphics.Bitmap
import android.graphics.Color
import androidx.palette.graphics.Palette

data class CarSkin(
    val id: String,
    val name: String,
    val desc: String,
    val bg: Int,
    val surface: Int,
    val surface2: Int,
    val text: Int,
    val textMuted: Int,
    val accent: Int,
    val accent2: Int,
    val border: Int,
    val radiusDp: Float,
    val hasGlow: Boolean
)

object SkinRepository {
    private fun c(hex: String): Int = Color.parseColor(hex)

    val skins: List<CarSkin> = listOf(
        CarSkin("geely", "Geely Cockpit", "графит + бирюзовый неон", c("#15181C"), c("#1F242A"), c("#2A3038"), c("#E8F1F2"), c("#8A99A3"), c("#19E3D4"), c("#FFB02E"), c("#33404A"), 16f, true),
        CarSkin("obsidian", "OEM Obsidian", "OLED чёрный", c("#000000"), c("#0B0B0B"), c("#151515"), c("#D8D8D8"), c("#777777"), c("#B0B0B0"), c("#6C8CFF"), c("#1C1C1C"), 12f, false),
        CarSkin("silver", "Daylight Silver", "светлая дневная", c("#EEF1F4"), c("#FFFFFF"), c("#E2E6EA"), c("#111820"), c("#55606B"), c("#0A66D8"), c("#FF7A00"), c("#C9D0D7"), 14f, false),
        CarSkin("bmw", "BMW Amber Classic", "чёрный + янтарь", c("#0A0A0A"), c("#161310"), c("#221C15"), c("#FFD9A0"), c("#A9875A"), c("#FF9A1F"), c("#FFCC66"), c("#3A2C1A"), 6f, true),
        CarSkin("audi", "Audi Virtual", "титан + алый", c("#17191B"), c("#22262A"), c("#2E3338"), c("#F0F0F0"), c("#8D949B"), c("#E4002B"), c("#C0C6CC"), c("#3A4046"), 4f, true),
        CarSkin("merc", "Mercedes Ambient", "индиго + неон", c("#0D0B24"), c("#18153A"), c("#231F50"), c("#ECE9FF"), c("#9A93CF"), c("#A66BFF"), c("#2EE6E0"), c("#352F6E"), 20f, true),
        CarSkin("porsche", "Porsche Chrono", "антрацит + красно-золотой", c("#1B1B1D"), c("#252527"), c("#323235"), c("#F5EFE3"), c("#9C958A"), c("#D5001C"), c("#C9A24A"), c("#45423D"), 10f, true),
        CarSkin("volvo", "Volvo Nordic", "серо-синий", c("#26303A"), c("#303C48"), c("#3B4957"), c("#EEF3F7"), c("#A3B2C0"), c("#7FB2DE"), c("#E8DCC6"), c("#4A5A6A"), 18f, false),
        CarSkin("tesla", "Tesla Minimal", "тёмно-серый", c("#1E1F21"), c("#2A2B2E"), c("#36383B"), c("#FFFFFF"), c("#9A9CA0"), c("#3E6AE1"), c("#FFFFFF"), c("#3C3E42"), 24f, false),
        CarSkin("glass", "CarPlay Glass", "стеклянные карточки", c("#1A2233"), c("#263147"), c("#32405C"), c("#FFFFFF"), c("#B9C3D6"), c("#5AC8FA"), c("#FF375F"), c("#445577"), 22f, true),
        CarSkin("dynamic", "Dynamic Cover", "под обложку трека", c("#111111"), c("#1C1C1C"), c("#262626"), c("#FFFFFF"), c("#AAAAAA"), c("#FF4D6D"), c("#FFD166"), c("#333333"), 18f, true),
        CarSkin("cyber", "Cyberpunk Neon", "карбон + жёлтый и циан", c("#0C0C0F"), c("#16161C"), c("#202029"), c("#F3F3F3"), c("#8B8B99"), c("#FCEE0A"), c("#00F0FF"), c("#2C2C38"), 2f, true),
        CarSkin("synth", "Synthwave 80s", "маджента + фиолет", c("#1A0B2E"), c("#2A1145"), c("#3A185D"), c("#FFE6FF"), c("#C79AD8"), c("#FF2FB3"), c("#8F5BFF"), c("#5A2A80"), 14f, true),
        CarSkin("carbon", "Carbon Sport", "карбон + красный", c("#111111"), c("#1B1B1B"), c("#262626"), c("#F2F2F2"), c("#8F8F8F"), c("#FF1E1E"), c("#FFFFFF"), c("#333333"), 6f, true),
        CarSkin("emerald", "Emerald GT", "изумруд + шампань", c("#06201A"), c("#0C2E25"), c("#123D31"), c("#F1EAD8"), c("#9FB8A9"), c("#D9B870"), c("#4FD1A1"), c("#1D4D3E"), 14f, true),
        CarSkin("ocean", "Midnight Ocean", "морской синий + бирюза", c("#061428"), c("#0C2140"), c("#122D55"), c("#E5F2FF"), c("#86A3C4"), c("#4FD8D0"), c("#5D8BFF"), c("#1D3A66"), 18f, true),
        CarSkin("espresso", "Warm Espresso", "шоколад + кремовое золото", c("#1C120D"), c("#2A1C15"), c("#38261D"), c("#F6E8D3"), c("#B49A80"), c("#E8C07A"), c("#C9784A"), c("#4A3428"), 16f, true),
        CarSkin("hud", "Night HUD", "зелёный фосфор", c("#0F130C"), c("#161C12"), c("#1E2618"), c("#9FE870"), c("#5F8A45"), c("#7CFF4F"), c("#C8FF8A"), c("#2C3A22"), 4f, true),
        CarSkin("alcantara", "Alcantara Copper", "матовый серый + медь", c("#2B2927"), c("#363431"), c("#42403C"), c("#EFE9E2"), c("#A59D93"), c("#C8794A"), c("#E0A878"), c("#4E4A45"), 12f, false),
        CarSkin("contrast", "Highway Contrast", "максимальный контраст", c("#000000"), c("#0A0A0A"), c("#171717"), c("#FFFFFF"), c("#DDDDDD"), c("#FFE600"), c("#00E5FF"), c("#FFFFFF"), 8f, false)
    )

    fun byIndex(index: Int): CarSkin = skins.getOrElse(index) { skins[0] }

    fun dynamicFromBitmap(base: CarSkin, bitmap: Bitmap?): CarSkin {
        if (bitmap == null || base.id != "dynamic") return base
        val palette = Palette.from(bitmap).generate()
        val accent = palette.getVibrantColor(palette.getLightVibrantColor(base.accent))
        val accent2 = palette.getLightVibrantColor(palette.getMutedColor(base.accent2))
        val dark = palette.getDarkMutedColor(palette.getDarkVibrantColor(Color.parseColor("#141418")))
        val bg = blend(dark, Color.BLACK, 0.55f)
        val surface = blend(dark, Color.BLACK, 0.28f)
        val surface2 = blend(dark, Color.WHITE, 0.08f)
        val border = blend(accent, Color.BLACK, 0.55f)
        return base.copy(bg = bg, surface = surface, surface2 = surface2, accent = accent, accent2 = accent2, border = border)
    }

    private fun blend(c1: Int, c2: Int, ratio: Float): Int {
        val inv = 1f - ratio
        val r = (Color.red(c1) * inv + Color.red(c2) * ratio).toInt().coerceIn(0, 255)
        val g = (Color.green(c1) * inv + Color.green(c2) * ratio).toInt().coerceIn(0, 255)
        val b = (Color.blue(c1) * inv + Color.blue(c2) * ratio).toInt().coerceIn(0, 255)
        return Color.rgb(r, g, b)
    }
}
