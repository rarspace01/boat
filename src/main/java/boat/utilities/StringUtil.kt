package boat.utilities

import java.text.Normalizer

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
    }
}