package com.example.translation

object PersianPostProcessor {

    fun clean(rawPersian: String, isEnglishQuestion: Boolean = false): String {
        var text = rawPersian
            .trim()
            .replace('ي', 'ی')
            .replace('ك', 'ک')
            .replace('?', '؟')
            .replace(Regex("^[\"'«»]+|[\"'«»]+$"), "")
            .replace(Regex("\\s+"), " ")
            .replace(" ،", "،")
            .replace(" .", ".")
            .replace(" ؟", "؟")
            .trim()

        if (text.isEmpty()) return ""

        if (isEnglishQuestion && !text.endsWith("؟")) {
            text = text.trimEnd('.', '!') + "؟"
        }

        return text
    }
}
