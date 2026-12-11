package dev.veradesk.controlled

object Shell {

    fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    /**
     * Android's `input text` uses %s for spaces and only reliably handles
     * printable ASCII. Everything else is replaced rather than risking shell
     * injection or silent corruption.
     */
    fun sanitizeInputText(value: String): String {
        val builder = StringBuilder(value.length)
        for (char in value) {
            builder.append(
                when {
                    char == ' ' -> "%s"
                    char.code in 33..126 -> char
                    char == '\n' || char == '\r' -> "%s"
                    else -> '?'
                }
            )
        }
        return builder.toString()
    }
}
