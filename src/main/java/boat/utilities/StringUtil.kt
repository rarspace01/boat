package boat.utilities

import java.text.Normalizer
import java.util.Locale

class StringUtil {

    companion object {
        /**
         * Folds accents and ligatures for matching, so "Aeon" finds "Æon" and "Ecole" finds "École".
         * Applied to both sides of a comparison, the result is not meant for display.
         */
        fun foldAccents(value: String): String {
            if (value.all { it.code < 128 }) return value
            val ligaturesFolded = value.replace("æ", "ae").replace("Æ", "AE").replace("œ", "oe").replace("Œ", "OE")
                .replace("ø", "o").replace("Ø", "O").replace("ß", "ss")
            return Normalizer.normalize(ligaturesFolded, Normalizer.Form.NFD).replace("\\p{M}+".toRegex(), "")
        }

        fun deductFirstTorrentLetter(preparedTorrentName: String): String {
            // replace Umlauts
            var preparedTorrentName = preparedTorrentName
            preparedTorrentName = preparedTorrentName.replace("[äÄ]".toRegex(), "A")
            preparedTorrentName = preparedTorrentName.replace("[öÖ]".toRegex(), "O")
            preparedTorrentName = preparedTorrentName.replace("[üÜ]".toRegex(), "U")

            // ligatures and accents fold to their base letter ("Æon" -> "A", "École" -> "E")
            preparedTorrentName = preparedTorrentName.replace("[æÆ]".toRegex(), "A").replace("[œŒøØ]".toRegex(), "O")
            preparedTorrentName = Normalizer.normalize(preparedTorrentName, Normalizer.Form.NFD).replace("\\p{M}+".toRegex(), "")

            // take only name infront of year, unless the name starts with it ("2001: A Sebaz Ocumaze")
            val split = preparedTorrentName.split("[1-2][0-9]{3}".toRegex()).dropLastWhile { it.isEmpty() }.toTypedArray()
            if (split.isNotEmpty() && split[0].isNotBlank()) {
                preparedTorrentName = split[0]
            }
            // remove articles
            preparedTorrentName = preparedTorrentName.replace("^(?:a|an|the|der|die|das)[ .]+".toRegex(RegexOption.IGNORE_CASE), "")
            //
            preparedTorrentName = preparedTorrentName.trim { it <= ' ' }
            preparedTorrentName = preparedTorrentName.replace("[\".]".toRegex(), "")
            // leading punctuation like the inverted marks of "¡Three Amigos!"
            preparedTorrentName = preparedTorrentName.replace("^[¡¿!?'\\-_]+".toRegex(), "")
            if (preparedTorrentName.isNotEmpty()) {
                preparedTorrentName = preparedTorrentName.substring(0, 1)
            }
            preparedTorrentName = preparedTorrentName.replace("[\\W]".toRegex(), "?")
            preparedTorrentName = preparedTorrentName.replace("[0-9]".toRegex(), "0-9")
            preparedTorrentName = preparedTorrentName.uppercase(Locale.getDefault())
            //
            return preparedTorrentName
        }
    }
}