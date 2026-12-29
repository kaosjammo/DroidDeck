package com.droiddeck.launcher.core

import androidx.annotation.StringRes
import com.droiddeck.launcher.R

enum class TranslationEngine(
    val id: String,
    @StringRes val labelRes: Int,
    @StringRes val detailRes: Int,
    val hudTag: String,
    val arm64ecDll: String,
    val supports32Bit: Boolean,
) {
    FEX(
        id = "fex",
        labelRes = R.string.translator_fex,
        detailRes = R.string.translator_hint,
        hudTag = "FEX",
        arm64ecDll = "libarm64ecfex.dll",
        supports32Bit = true,
    ),
    HEX(
        id = "hex",
        labelRes = R.string.translator_hex,
        detailRes = R.string.translator_hex_note,
        hudTag = "HEX",
        arm64ecDll = "hex.dll",
        supports32Bit = false,
    );

    companion object {
        const val ENV_KEY = "DROIDDECK_TRANSLATOR"
        val DEFAULT = FEX

        // Explicitly pin v2 so older hex.dll builds cannot fall back to stage3a.
        val HEX_DEFAULT_ENV: Map<String, String> = linkedMapOf(
            "HEX_ENGINE" to "v2",
            "HEX_CACHE" to "1",
            "HEX_CODE_CACHE_MB" to "64",
        )

        fun fromIdOrNull(id: String?): TranslationEngine? =
            entries.firstOrNull { it.id.equals(id?.trim(), ignoreCase = true) }

        fun fromId(id: String?): TranslationEngine = fromIdOrNull(id) ?: DEFAULT

        fun detectFromProc(mapsText: String?, environText: String?): TranslationEngine? {
            if (!mapsText.isNullOrEmpty()) {
                var sawFex = false
                for (line in mapsText.lineSequence()) {
                    val lower = line.lowercase()
                    if (lower.endsWith("/hex.dll") || lower.endsWith("\\hex.dll")) return HEX
                    if (lower.endsWith("/libarm64ecfex.dll") ||
                        lower.endsWith("/libwow64fex.dll") ||
                        lower.endsWith("/libarm64ecfex.so") ||
                        lower.endsWith("/libwow64fex.so")
                    ) {
                        sawFex = true
                    }
                }
                if (sawFex) return FEX
            }
            if (!environText.isNullOrEmpty()) {
                val entries = environText.split('\u0000')
                val hodll64 = entries.firstOrNull { it.startsWith("HODLL64=") }?.substringAfter('=')
                if (hodll64.equals("hex.dll", ignoreCase = true)) return HEX
                if (hodll64.equals("libarm64ecfex.dll", ignoreCase = true)) return FEX
                val configured = entries.firstOrNull { it.startsWith("$ENV_KEY=") }?.substringAfter('=')
                fromIdOrNull(configured)?.let { return it }
                if (entries.any { it.startsWith("FEX_") || it.equals("HODLL=libwow64fex.dll", ignoreCase = true) }) {
                    return FEX
                }
            }
            return null
        }
    }
}
