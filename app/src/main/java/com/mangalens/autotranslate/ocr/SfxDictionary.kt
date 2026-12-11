package com.mangalens.autotranslate.ocr

/**
 * Curated lightweight Japanese & Korean manga SFX (onomatopoeia) dictionary.
 * Zero network cost, zero ML model weight, instant (<0.05 ms) normalized lookup.
 */
object SfxDictionary {

    private val TRIM_PUNCT = Regex("[!！?？…・。.\\s~〜～ーッっ]+$")
    private val LEADING_PUNCT = Regex("^[!！?？…・。.\\s~〜～]+")
    private val PROLONG_RUN = Regex("[ー〜～]{2,}")
    private val REPEAT_TRIPLE = Regex("(.)\\1{2,}")
    private val REPEAT_DOUBLE = Regex("(.)\\1")

    private val DICTIONARY: Map<String, String> = mapOf(
        // Menacing / rumble / heavy impact
        "ゴゴ" to "RUMBLE",
        "ゴゴゴ" to "RUMBLE",
        "ドゴ" to "BOOM",
        "ドゴン" to "BOOM",
        "ドォン" to "BOOM",
        "ドン" to "BAM!",
        "ドドン" to "DOOM!",
        "ドーン" to "BOOM!",
        "バァン" to "BANG!",
        "バン" to "BANG!",
        "バーン" to "BAM!",
        "ボカン" to "KABOOM!",
        "ドカン" to "KABOOM!",
        "ズドン" to "THOOM!",
        "ズドーン" to "THOOM!",
        "ガシャン" to "CRASH!",
        "ガシャ" to "CRASH!",
        "ガチャン" to "CLANK!",
        "バキン" to "CRACK!",
        "パキン" to "SNAP!",
        "メキ" to "CREAK",
        "ミシ" to "CREAK",
        "ボキ" to "CRACK!",
        "グシャ" to "CRUSH!",
        "ドサ" to "THUD",
        "バタ" to "THUD",
        "ガン" to "CLANG!",
        "キィン" to "SHING!",
        "キン" to "CLANG!",
        "カキン" to "CLASH!",
        "ガキン" to "CLANG!",
        // Speed / slashes / wind
        "シュ" to "WHOOSH",
        "シュッ" to "SWISH",
        "ビュ" to "WHOOSH",
        "ビュー" to "WHOOSH",
        "ゴォ" to "ROAR",
        "ブォ" to "WHOOSH",
        "ザッ" to "DASH",
        "ダッ" to "DASH!",
        "バッ" to "FWOOSH!",
        "パッ" to "FLASH!",
        "サッ" to "SWISH",
        "スッ" to "SLIP",
        "スパ" to "SLASH!",
        "ザン" to "SLASH!",
        "ズバ" to "SLASH!",
        "ザク" to "STAB!",
        "グサ" to "STAB!",
        "ブス" to "PIERCE!",
        "ヒュ" to "WHOOSH",
        "ヒュン" to "ZIP!",
        "ギュン" to "ZOOM!",
        "キュ" to "SQUEAK",
        // Heartbeat / emotion / shock
        "ドキ" to "THUMP",
        "ドキドキ" to "BA-DUMP",
        "ドクン" to "THUMP",
        "ドキン" to "GASP!",
        "ギク" to "FLINCH!",
        "ビク" to "JOLT!",
        "ゾク" to "SHIVER",
        "ゾワ" to "CHILL",
        "ブル" to "TREMBLE",
        "ガタ" to "RATTLE",
        "ガタガタ" to "SHAKING",
        "プル" to "TREMBLE",
        "ハッ" to "GASP!",
        "ホッ" to "PHEW",
        "フッ" to "HEH",
        "ニヤ" to "SMIRK",
        "ニコ" to "SMILE",
        "ムス" to "POUT",
        "イラ" to "TWITCH",
        "ピキ" to "SNAP",
        "ジロ" to "STARE",
        "ジー" to "STARE...",
        "チラ" to "GLANCE",
        "キョロ" to "LOOK AROUND",
        "ボォ" to "DAZE",
        "シーン" to "SILENCE...",
        "シン" to "SILENCE...",
        // Crowd / nature / ambient
        "ザワ" to "MURMUR",
        "ザワザワ" to "MURMUR...",
        "ワイワイ" to "CHATTER",
        "ガヤ" to "CHATTER",
        "ヒソ" to "WHISPER",
        "コソ" to "SNEAK",
        "シト" to "DRIZZLE",
        "ザァ" to "POUR",
        "ザー" to "POUR",
        "ピカ" to "FLASH",
        "キラキラ" to "SPARKLE",
        "キラ" to "GLINT",
        "ギラ" to "GLARE",
        "メラ" to "BLAZE",
        "ボッ" to "FWOOSH",
        "パチ" to "SNAP",
        "パチパチ" to "CLAP CLAP",
        "ポチ" to "CLICK",
        "カチ" to "CLICK",
        "ガチャ" to "CLACK",
        "コン" to "KNOCK",
        "トントン" to "TAP TAP",
        "ピンポン" to "DING-DONG",
        "プルル" to "RING RING",
        "ジリリ" to "BRRRING!",
        // Physical contact / grabs
        "ギュ" to "SQUEEZE",
        "グッ" to "GRIP",
        "ガシ" to "GRAB!",
        "パシ" to "SMACK!",
        "ビシ" to "WHACK!",
        "ペチ" to "SLAP",
        "ポン" to "PAT",
        "ナデ" to "PAT PAT",
        "モグ" to "MUNCH",
        "ゴク" to "GULP",
        "ゴクン" to "GULP",
        "ズズ" to "SLURP",
        "ハァ" to "PANT",
        "ゼェ" to "GASP",
        "クス" to "CHUCKLE",
        "クスクス" to "GIGGLE",
        "ゲホ" to "COUGH",
        "コツ" to "TAP",
        "スタ" to "STEP",
        "タタ" to "DASH",
        // Korean manhwa common SFX
        "두근" to "BA-DUMP",
        "두근두근" to "BA-DUMP",
        "쿵" to "THUD!",
        "쾅" to "BAM!",
        "우르릉" to "RUMBLE",
        "번쩍" to "FLASH!",
        "반짝" to "SPARKLE",
        "휘익" to "WHOOSH",
        "슈욱" to "SWISH",
        "탁" to "SNAP",
        "딱" to "CLICK",
        "쩍" to "CRACK!",
        "와장창" to "CRASH!",
        "뚝" to "DRIP",
        "후욱" to "WHOOSH",
        "스윽" to "SLIP",
        "쓱" to "SLIP",
        "흠칫" to "FLINCH",
        "부르르" to "TREMBLE",
        "덜덜" to "SHIVER",
        "피식" to "SMIRK",
        "씨익" to "GRIN",
        "꿀꺽" to "GULP",
        "털썩" to "THUMP",
        "벌떡" to "JOLT UP",
        "달칵" to "CLACK",
        "찰칵" to "CLICK",
        "웅성" to "MURMUR",
        "정적" to "SILENCE...",
    )

    fun lookup(raw: String): String? {
        val cleaned = raw.trim()
            .replace(LEADING_PUNCT, "")
            .replace(Regex("\\s+"), "")
        if (cleaned.isEmpty() || cleaned.length > 12) return null

        val trimmed = cleaned.replace(TRIM_PUNCT, "")
        val normalizedProlong = PROLONG_RUN.replace(trimmed, "ー")

        // Try direct, trimmed, prolong-collapsed, repeat-collapsed (preserving small vowels like ドォン), then small-vowel stripped
        DICTIONARY[cleaned]?.let { return it }
        DICTIONARY[trimmed]?.let { return it }
        DICTIONARY[normalizedProlong]?.let { return it }

        val trimmedSingleRepeat = REPEAT_TRIPLE.replace(trimmed, "$1")
        DICTIONARY[trimmedSingleRepeat]?.let { return it }
        val trimmedDoubleRepeat = REPEAT_DOUBLE.replace(trimmed, "$1")
        DICTIONARY[trimmedDoubleRepeat]?.let { return it }

        val noSmallVowel = trimmed.replace(Regex("[ァィゥェォぁぃぅぇぉー〜～]"), "")
        DICTIONARY[noSmallVowel]?.let { return it }

        val tripleCollapsed = REPEAT_TRIPLE.replace(noSmallVowel, "$1$1")
        DICTIONARY[tripleCollapsed]?.let { return it }

        val doubleCollapsed = REPEAT_DOUBLE.replace(noSmallVowel, "$1")
        DICTIONARY[doubleCollapsed]?.let { return it }

        // Check repeated 2-char unit (e.g. "ゴゴゴゴ" -> "ゴゴ", "ザワザワザワ" -> "ザワ")
        if (noSmallVowel.length >= 4) {
            val unit2 = noSmallVowel.substring(0, 2)
            if (noSmallVowel.chunked(2).all { it == unit2 || it == unit2.take(1) }) {
                DICTIONARY[unit2]?.let { return it }
            }
        }
        return null
    }

    fun isKnownSfx(raw: String): Boolean = lookup(raw) != null
}
