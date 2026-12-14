package io.github.kgcaudit.reader.document.comic

import io.github.kgcaudit.reader.document.io.Unicode

/**
 * 만화 파일 · 폴더 이름 하나를 읽은 결과.
 *
 * 숫자 칸은 모두 null 이 "이름에 없음" 이다 — 0 과 다르다(CLAUDE.md 규칙 5). "0권" 은 [volume] = 0.0 이고, 그래서
 * 특별편으로 친다. null 을 0 으로 뭉개면 번호 없는 외전과 0권이 같은 자리에 겹쳐 같은 권 둘로 보인다.
 *
 * @param series 번호 표시 앞의 작품 이름(꼬리표를 지운 것). 이름에 작품 이름이 없으면(예: "001화") 빈 글.
 * @param volumeEnd 범위("4-6권")의 끝. 있으면 합본이다.
 * @param part "2부" · "시즌2" — 권 · 화보다 위의 순서.
 * @param special 외전 · 특별편 · 번외 · SP · 0권.
 * @param complete 이름에 완결 표시("(완)" "[완결]" "(完)")가 있었다.
 * @param half 한 권을 나눈 책의 몇째("1권 상" · "2권 (하)" · "前編"): 1 상, 2 중, 3 하. 없으면 null — 빠뜨리면 상 · 하가
 *   같은 권 둘로 겹쳐 하권이 사본으로 숨었다.
 */
data class ComicName(
    val series: String,
    val volume: Double? = null,
    val volumeEnd: Double? = null,
    val chapter: Double? = null,
    val chapterEnd: Double? = null,
    val part: Int? = null,
    val special: Boolean = false,
    val complete: Boolean = false,
    val half: Int? = null,
    /** 꼬리표를 지운 이름 전체. 번호를 못 읽었을 때 보이는 이름으로 쓴다. */
    val cleaned: String = series,
    /**
     * 번호가 "권" 같은 표시 없이 끝의 숫자에서 나왔다("3월의 라이온 5", "001"). 웹툰의 화 폴더는 흔히 숫자뿐이라
     * 묶을 때 권이 아니라 화로 고쳐 읽는다.
     */
    val bareNumber: Boolean = false,
) {
    val isRange: Boolean get() = volumeEnd != null || chapterEnd != null
    val hasNumber: Boolean get() = volume != null || chapter != null

    companion object {

        private val COMPLETE = Regex("""[(\[【]\s*(?:완결?|完)\s*[)\]】]""")
        private val LEADING_TAG = Regex("""^\s*[\[(【{][^\])】}]*[\])】}]\s*""")
        // 닫는 ] · } 도 꼭 \ 로 막는다. 안드로이드 정규식(ICU)은 짝 없는 ] · } 를 문법 오류로 봐서, 막지 않았던 0.33.0 은
        // 만화가 하나라도 있는 휴대폰에서 켜자마자 죽었다(PC 시험은 통과 — RegexPortabilityTest 가 이제 원본을 검사한다).
        private val ANY_TAG = Regex("""\([^)]*\)|\[[^\]]*\]|\{[^}]*\}|【[^】]*】""")
        // 숫자 사이의 점(12.5)은 남기고, 낱말을 잇는 점 · 밑줄만 띄어쓰기로.
        private val SEPARATOR = Regex("""_|(?<!\d)\.|\.(?!\d)""")
        private val SPACES = Regex("""\s+""")

        private const val NUM = """(\d+(?:\.\d+)?)"""

        /** 권 앞의 "제" · "第"(일본 · 중국 이름은 "第01巻"). 빠지면 "第" 가 작품 이름 끝에 붙어 "ワンピース 01巻" 과 다른 작품이 됐다. */
        private const val ORD = """(?:제|第)?\s*"""

        /** 권 표시: 한국 "권", 일본 "巻", 중국 "卷" · "冊"(册). */
        private const val VOL = """(?:권|巻|卷|冊|册)"""

        /**
         * 범위의 이음표. 붙임표(-) · 물결(~ ∼)에 더해 줄표(– —)도 받는다 — 맥 · 워드에서 붙인 이름은 "4–6권" 처럼 줄표가
         * 들어가는데, 이것을 놓치면 "작품 4–" 와 "6권" 으로 갈려 합본이 엉뚱한 작품이 됐다.
         */
        private const val DASH = """[-~∼–—]"""

        // 먼저 맞는 것을 쓴다. 범위가 낱권보다 앞이다 — "4-6권" 을 6권으로 읽으면 합본이 6권 자리를 빼앗는다.
        private val VOLUME_RANGE = listOf(
            Regex("""$ORD$NUM\s*$DASH\s*$NUM\s*$VOL"""),
            Regex("""(?i)(?<![a-z])(?:v|vol\.?|volume)\s*$NUM\s*$DASH\s*$NUM(?!\d)"""),
        )
        private val CHAPTER_RANGE = Regex("""$ORD$NUM\s*$DASH\s*$NUM\s*(?:화|회|話|回)""")
        private val VOLUME = listOf(
            Regex("""$ORD$NUM\s*$VOL"""),
            Regex("""(?i)(?<![a-z])(?:v|vol\.?|volume)\s*$NUM(?!\d)"""),
        )
        // "c001" 은 영문 스캔의 화 표시(Mihon · Kavita 가 쓰는 꼴). 빠지면 "One Piece c1000" 이 1000권이 되고 작품도 갈렸다.
        private val CHAPTER = listOf(
            Regex("""$ORD$NUM\s*(?:화|회|話|回)"""),
            Regex("""(?i)(?<![a-z])(?:ch|chapter|ep|episode|c)\.?\s*$NUM(?!\d)"""),
        )
        private val PART = listOf(
            Regex("""제?\s*(\d+)\s*부(?!록)"""),
            Regex("""시즌\s*(\d+)"""),
            Regex("""(\d+)\s*시즌"""),
            Regex("""(?<![A-Za-z])[Ss](\d{1,2})(?![\dA-Za-z])"""),
        )
        private val SPECIAL = listOf(
            Regex("""외전|특별편|번외편?|단편|부록"""),
            Regex("""(?i)(?<![a-z])(?:sp|special|extra|omake)(?![a-z])\s*\d*"""),
        )
        private val TRAILING = Regex("""(?<![\d.])(\d{1,4}(?:\.\d+)?)\s*$""")

        /** 끝의 표시 없는 범위("나혼렙 001-010"). 묶음 파일의 흔한 이름인데, 놓치면 끝 숫자만 읽혀 묶음마다 작품이 갈렸다. */
        private val TRAILING_RANGE = Regex("""(?<![\d.])(\d{1,4})\s*$DASH\s*(\d{1,4})\s*$""")

        /**
         * 번호 뒤에 낱말이 더 붙은 이름("원피스 03 고화질" · "01 나루토"). 앞뒤가 띄어 쓴 숫자 하나만 본다 — "20세기" 처럼
         * 글자에 붙은 숫자는 제목이다. 뒤에 숫자가 더 있으면 어느 것이 번호인지 모르니 읽지 않는다.
         */
        private val LOOSE = Regex("""(?:^|(?<=[\s\-–—]))(\d{1,4}(?:\.\d+)?)(?=\s+\D+$)""")
        private val LEADING = Regex("""^(\d{1,4}(?:\.\d+)?)(?=\s+\D+$)""")

        /** 괄호 안에 번호만 있는 꼬리표("나루토 (1)" · "[01] 나루토"). 연도는 뺀다. */
        private val NUMBER_TAG = Regex("""[(\[【{]\s*(\d{1,4}(?:\.\d+)?)\s*[)\]】}]""")

        /** 해상도 · 화질 꼬리표가 괄호 없이 붙은 것. 남겨 두면 "진격의거인 01 1600px" 의 끝 숫자가 번호를 가렸다. */
        private val NOISE = Regex("""(?i)(?<![a-z\d])\d{3,4}\s*(?:px|p)(?![a-z])|(?<![가-힣])(?:초?고화질|저화질|화질보정)(?![가-힣])""")

        private val HALF = Regex("""^\s*(?:권|巻|卷)?\s*[(\[]?\s*(상|중|하|上|中|下|전편|후편|前編|後編|前篇|後篇)(?![가-힣A-Za-z])""")
        private val HALF_TAG = Regex("""[(\[]\s*(상|중|하|上|中|下|전편|후편|前編|後編)\s*[)\]]""")

        private fun halfOf(word: String): Int? = when (word) {
            "상", "上", "전편", "前編", "前篇" -> 1
            "중", "中" -> 2
            "하", "下", "후편", "後編", "後篇" -> 3
            else -> null
        }

        private fun isYear(raw: String): Boolean = raw.length == 4 && !raw.contains('.') && raw.toInt() in 1900..2099

        /**
         * 전각 영숫자 · 괄호("１２권" "（完）")를 반각으로. 일본 · 중국에서 온 이름에 흔하다 — 그대로 두면 숫자로 읽히지 않아
         * 권마다 다른 작품이 되고, 남은 이름도 "１, １０, ２" 순으로 섰다. NFKC 를 쓰지 않는 까닭: 한글 호환 자모("ㅋㅋ")까지
         * 풀어 써 이름이 깨진다.
         */
        fun foldWidth(text: String): String {
            if (text.none { it in '！'..'～' || it == '　' }) return text
            val sb = StringBuilder(text.length)
            for (c in text) sb.append(
                when (c) {
                    in '！'..'～' -> (c.code - 0xFEE0).toChar()
                    '　' -> ' '
                    else -> c
                },
            )
            return sb.toString()
        }
        private val EDGE = Regex("""^[\s\-–—_#:·~,.]+|[\s\-–—_#:·~,.]+$""")

        private val EXTENSION = Regex("""\.[A-Za-z0-9]{1,5}$""")

        /**
         * 확장자를 뗀 이름. 확장자로 보는 것은 점 뒤의 영문 · 숫자 다섯 자 이하이고 영문이 하나는 있는 것뿐이다 —
         * 그래야 "7.5권" 의 ".5권" 이나 "12.5" 의 ".5" 를 확장자로 잘못 떼어 7권 · 12권이 되지 않는다.
         * 점으로만 시작하는 이름(숨김 파일)은 그대로.
         */
        fun stem(name: String): String {
            val m = EXTENSION.find(name) ?: return name
            if (m.range.first == 0 || m.value.none { it.isLetter() }) return name
            return name.substring(0, m.range.first)
        }

        /**
         * [name](확장자 포함 가능)을 읽는다. 어떤 글이 와도 예외를 던지지 않는다 — 이름 하나 때문에 훑기가 멈추면
         * 그 폴더의 책이 통째로 사라진다(규칙 6).
         */
        fun parse(name: String, hasExtension: Boolean = true): ComicName {
            val original = Unicode.nfc(if (hasExtension) stem(name) else name)
            var s = NOISE.replace(foldWidth(original), " ")
            // 꼬리표를 지우기 전에 번호만 든 괄호 · 상하 괄호를 적어 둔다 — 다른 데서 번호를 못 찾을 때 쓴다.
            val tagNumber = NUMBER_TAG.findAll(s).map { it.groupValues[1] }.firstOrNull { !isYear(it) }?.toDoubleOrNull()
            val tagHalf = HALF_TAG.find(s)?.let { halfOf(it.groupValues[1]) }
            val complete = COMPLETE.containsMatchIn(s)
            s = COMPLETE.replace(s, " ")
            // 앞쪽 [작가] · [그룹] 은 작품 이름이 아니다. 단, 꼬리표만 있는 이름이면 그것이 이름이다.
            var stripped = s
            while (true) {
                val m = LEADING_TAG.find(stripped) ?: break
                val rest = stripped.substring(m.range.last + 1)
                if (rest.isBlank()) break
                stripped = rest
            }
            val untagged = ANY_TAG.replace(stripped, " ").takeIf { it.isNotBlank() } ?: stripped
            val text = SPACES.replace(SEPARATOR.replace(untagged, " "), " ").trim()

            var cut = text.length
            fun mark(r: IntRange) { if (r.first < cut) cut = r.first }

            var volume: Double? = null
            var volumeEnd: Double? = null
            var chapter: Double? = null
            var chapterEnd: Double? = null
            var part: Int? = null
            var special = false
            var bare = false
            var volumeAt = -1

            VOLUME_RANGE.firstNotNullOfOrNull { it.find(text) }?.let {
                volume = it.groupValues[1].toDoubleOrNull()
                volumeEnd = it.groupValues[2].toDoubleOrNull()
                volumeAt = it.range.last + 1
                mark(it.range)
            }
            if (volume == null) VOLUME.firstNotNullOfOrNull { it.find(text) }?.let {
                volume = it.groupValues[1].toDoubleOrNull()
                volumeAt = it.range.last + 1
                mark(it.range)
            }
            CHAPTER_RANGE.find(text)?.let {
                chapter = it.groupValues[1].toDoubleOrNull()
                chapterEnd = it.groupValues[2].toDoubleOrNull()
                mark(it.range)
            }
            if (chapter == null) CHAPTER.firstNotNullOfOrNull { it.find(text) }?.let {
                chapter = it.groupValues[1].toDoubleOrNull()
                mark(it.range)
            }
            PART.firstNotNullOfOrNull { it.find(text) }?.let {
                part = it.groupValues[1].toIntOrNull()
                mark(it.range)
            }
            SPECIAL.firstNotNullOfOrNull { it.find(text) }?.let {
                special = true
                mark(it.range)
            }
            var seriesAfter: String? = null
            if (volume == null && chapter == null && !special) {
                TRAILING_RANGE.find(text)?.takeIf { m -> !isYear(m.groupValues[1]) && !isYear(m.groupValues[2]) }?.let {
                    val a = it.groupValues[1]
                    val start = a.toDouble()
                    val end = it.groupValues[2].toDouble()
                    if (end > start) {
                        // 세 자리로 채운 번호("001-010")나 100 을 넘는 번호는 화 묶음이다. 권이 백 권을 넘는 일은 드물다.
                        if (a.length >= 3 || end >= 100) { chapter = start; chapterEnd = end } else { volume = start; volumeEnd = end }
                        mark(it.range)
                    }
                }
            }
            if (volume == null && chapter == null && !special) {
                TRAILING.find(text)?.let {
                    val raw = it.groupValues[1]
                    val n = raw.toDoubleOrNull()
                    // 네 자리 1900~2099 는 연도다("1984", "Title 2019") — 번호로 읽으면 제목이 잘린다.
                    // 이름 전체가 숫자뿐이면("001") 그 숫자가 번호이고 작품 이름은 없다.
                    if (!isYear(raw) && n != null) {
                        volume = n
                        bare = true
                        volumeAt = it.range.last + 1
                        mark(it.range)
                    }
                }
            }
            // 번호 뒤에 낱말이 붙은 이름: 뒤쪽 숫자를 먼저("원피스 03 고화질"), 다음에 맨 앞 숫자("01 나루토").
            if (volume == null && chapter == null && !special) {
                val m = LOOSE.findAll(text).lastOrNull { it.range.first > 0 && !isYear(it.groupValues[1]) }
                    ?: LEADING.find(text)?.takeIf { !isYear(it.groupValues[1]) }
                if (m != null) {
                    volume = m.groupValues[1].toDoubleOrNull()
                    bare = true
                    volumeAt = m.range.last + 1
                    if (m.range.first == 0) seriesAfter = text.substring(m.range.last + 1) else mark(m.range)
                }
            }
            // 마지막으로 괄호 속 번호("나루토 (1)"). 이것을 버리면 열두 권이 모두 번호 없는 "나루토" 가 되어 한 권만 보였다.
            if (volume == null && chapter == null && !special && tagNumber != null) {
                volume = tagNumber
                bare = true
            }
            val half = if (volume == null) null
            else (if (volumeAt >= 0) HALF.find(text.substring(volumeAt))?.let { halfOf(it.groupValues[1]) } else null) ?: tagHalf
            if (volume == 0.0 && volumeEnd == null) special = true

            val series = EDGE.replace(seriesAfter ?: text.substring(0, cut), "").let { SPACES.replace(it, " ") }
            return ComicName(
                series = series,
                volume = volume,
                volumeEnd = volumeEnd,
                chapter = chapter,
                chapterEnd = chapterEnd,
                part = part,
                special = special,
                complete = complete,
                half = half,
                // 다 지우고 아무것도 안 남으면(이름이 "(완)" 뿐) 원래 이름을 보인다 — 빈 줄은 무엇인지 모른다.
                cleaned = text.ifBlank { s.trim() }.ifBlank { original.trim() },
                bareNumber = bare,
            )
        }

        /**
         * 이름 열쇠: 띄어쓰기 · 기호 · 대소문자 · 전각을 지운 이름. 이 열쇠가 같으면 어느 폴더에 있든 한 작품이다
         * ("원피스 01" 과 "[오다] 원피스 02권 (완)" 은 둘 다 `원피스`). 글자 · 숫자가 하나도 없으면 빈 글.
         */
        fun key(series: String): String =
            Unicode.nfkc(series)
                .lowercase()
                .filter { it.isLetterOrDigit() }
    }
}
