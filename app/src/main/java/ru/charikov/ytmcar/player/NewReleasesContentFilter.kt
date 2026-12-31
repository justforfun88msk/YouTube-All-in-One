package ru.charikov.ytmcar.player

import ru.charikov.ytmcar.ytm.YtmTrack
import java.util.Locale

/**
 * Keeps English, European (FR/DE/IT and similar Latin) and Russian new releases.
 * Drops India / South Asia, Mexico / Latin America, East & Southeast Asia, and Middle East scripts.
 */
object NewReleasesContentFilter {
    fun filter(tracks: List<YtmTrack>): List<YtmTrack> = tracks.filter { isAllowed(it) }

    fun isAllowed(track: YtmTrack): Boolean {
        val blob = listOf(track.title, track.artist, track.album).joinToString(" ")
        if (blob.isBlank()) return false
        if (containsBlockedScript(blob)) return false
        if (blob.any { it == '¿' || it == '¡' || it == 'ñ' || it == 'Ñ' }) return false
        if (blob.any { it == 'ğ' || it == 'Ğ' || it == 'ş' || it == 'Ş' || it == 'ı' || it == 'İ' }) return false
        val text = " " + normalize(blob) + " "
        if (BLOCKED_PHRASES.any { text.contains(it) }) return false
        if (BLOCKED_WORDS.any { containsWord(text, it) }) return false
        return true
    }

    private fun containsBlockedScript(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            if (!Character.isLetter(cp)) continue
            val block = Character.UnicodeBlock.of(cp) ?: continue
            if (block == Character.UnicodeBlock.BASIC_LATIN ||
                block == Character.UnicodeBlock.LATIN_1_SUPPLEMENT ||
                block == Character.UnicodeBlock.LATIN_EXTENDED_A ||
                block == Character.UnicodeBlock.LATIN_EXTENDED_B ||
                block == Character.UnicodeBlock.LATIN_EXTENDED_ADDITIONAL ||
                block == Character.UnicodeBlock.CYRILLIC ||
                block == Character.UnicodeBlock.CYRILLIC_SUPPLEMENTARY ||
                block == Character.UnicodeBlock.CYRILLIC_EXTENDED_A ||
                block == Character.UnicodeBlock.CYRILLIC_EXTENDED_B
            ) {
                continue
            }
            return true
        }
        return false
    }

    private val RE_MARKS = Regex("\\p{M}+")
    private val RE_NON_ALNUM = Regex("[^\\p{L}\\p{N}]+")
    private val RE_SPACES = Regex("\\s+")

    private fun normalize(value: String): String {
        val folded = java.text.Normalizer.normalize(value.lowercase(Locale.ROOT), java.text.Normalizer.Form.NFD)
            .replace(RE_MARKS, "")
        return folded
            .replace('ё', 'е')
            .replace(RE_NON_ALNUM, " ")
            .trim()
            .replace(RE_SPACES, " ")
    }

    private fun containsWord(padded: String, word: String): Boolean {
        return padded.contains(" " + word + " ")
    }

    private val BLOCKED_PHRASES = listOf(
        " t series ", " zee music ", " sony music india ", " speed records ",
        " full video song ", " video oficial ", " en vivo ", " musica mexicana ",
        " regional mexicano ", " funk carioca ", " k pop ", " j pop ", " t pop ",
        " yo yo ", " sidhu moose ", " karan aujla ", " ap dhillon ", " honey singh ",
        " guru randhawa ", " jass manak ", " shreya ghoshal ", " neha kakkar ",
        " jubin nautiyal ", " darshan raval ", " armaan malik ", " vishal mishra ",
        " peso pluma ", " fuerza regida ", " junior h ", " natanael cano ",
        " eslabon armado ", " grupo frontera ", " carin leon ", " christian nodal ",
        " bad bunny ", " karol g ", " j balvin ", " rauw alejandro ", " myke towers ",
        " daddy yankee ", " nicky jam ", " luis r conriquez ", " tito double p ",
        " gabito ballesteros ", " neton vega ", " oscar maydon ", " calibre 50 ",
        " los tigres ", " julion alvarez ", " alfredo olivas ", " eden munoz ",
        " el fantasma ", " becky g ", " el alfa ", " eladio carrion ",
        " mi vida ", " te quiero ", " te amo ", " sin ti ", " la noche ",
        " el amor ", " por que ", " para ti ", " diljit ", " arijit ",
        " bollywood ", " punjabi ", " bhojpuri ", " haryanvi ", " bhangra ",
        " corrido ", " corridos ", " tumbados ", " reggaeton ", " regueton ",
        " bachata ", " mariachi ", " ranchera ", " norteño ", " norteno ",
        " cumbia ", " merengue ", " dembow ", " perreo ", " vallenato ",
        " sertanejo ", " pagode ", " desi ", " hindi ", " tamil ", " telugu ",
        " kannada ", " malayalam ", " marathi ", " gujarati ", " ghazal ",
        " qawwali ", " jukebox ", " kpop ", " jpop ", " pinoy ", " amapiano ",
        " afrobeat ", " afrobeat ", " habibi ", " saregama ", " badshah ",
        " pritam ", " anirudh ", " bohemia ", " divine ", " hanumankind ",
        " shubh ", " feid ", " maluma ", " anuel ", " ozuna ", " shakira ",
        " arcangel ", " quevedo ", " bizarrap ", " bzrp ", " pyaar ", " ishq ",
        " gabru ", " sajna ", " sanam ", " zindagi ", " mohabbat ", " bewafa ",
        " duniya ", " contigo ", " conmigo ", " corazon ", " siempre ", " besos ",
        " llorar ", " mentiras ", " mujer ", " fuego ", " barrio ", " tequila ",
        " rancho ", " letra ", " version ", " lyrical ",
        " spanish ", " navidad ", " brega ", " afrobeats ", " afro beats ", " seyi vibez ",
        " forro ", " resenha ", " arrocha ", " paredao ", " jaiye ", " olamide ",
        " stray kids ", " suiatsu ", " sikh ", " nawaj ", " ansari ", " ingrata ",
        " las dos ", " latino vibes ", " meu amor ", " cabelinho ", " dricka ",
        " bate o pe ", " vespora ", " natal ", " mc junior ", " funk ",
        " videoclip ", " grupo firme ", " bom dia ", " mc tuto ", " montagem ", " lyrikali ", " amor ilegal ",
        " los piojos ", " babilonia ", " tu piel ", " al shami ", " hawiyyah ", " semicenk ", " gazze "
    )

    // Short Romanized Hindi/Punjabi and Spanish tokens, matched as whole words only.
    private val BLOCKED_WORDS = listOf(
        "tera", "mera", "yaar", "jatt", "kudi", "meri", "teri", "dil", "hai", "nahi", "hum",
        "quiero", "eres", "soy", "pero", "donde", "cuando", "loco", "loca", "calle",
        "mora", "xavi", "yalla", "opm", "tips", "yrf"
    )
}
