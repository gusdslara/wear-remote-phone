package com.gusdslara.wearphone.core

/**
 * Números que o app formata enquanto se digita: telefone, CPF, data, cartão, valor. "11987" e "(11) 987" são o mesmo
 * número, e as posições de um valem no outro contando os dígitos a partir do fim (o começo pode ganhar zeros: "0,05").
 */
object Digits {
    private val CURRENCY = Regex("^\\s*[A-Z]{0,3}\\$")

    /** Os dois textos são o mesmo número, a menos da formatação? */
    fun same(a: String, b: String): Boolean {
        val x = of(a) ?: return false
        val y = of(b) ?: return false
        if (x == y) return true
        val n = x.trimStart('0')
        return n.isNotEmpty() && n == y.trimStart('0')
    }

    /** Leva para [theirs] a troca feita de [base] a [mine]; null se [base] e [theirs] não são o mesmo número. */
    fun rebase(base: String, mine: String, theirs: String): TextBuf? {
        if (!same(base, theirs)) return null
        if (mine.isEmpty()) return TextBuf.EMPTY
        val d = TextDiff.of(base, mine)
        val at = theirs.indices.filter { theirs[it].isDigit() }
        val after = count(base.substring(d.end))
        val removed = count(base.substring(d.start, d.end))
        val to = (at.size - after).coerceAtLeast(0)
        val from = (to - removed).coerceAtLeast(0)
        val start: Int
        val end: Int
        if (from < to) { start = at[from]; end = at[to - 1] + 1 }
        else { start = at.getOrElse(to) { theirs.length }; end = start }
        val cursor = start + d.text.length
        return TextBuf.of(theirs.replaceRange(start, end, d.text), cursor, cursor)
    }

    private fun count(s: String) = s.count { it.isDigit() }

    /** Os dígitos de um texto que é só número e pontuação; null se houver outra coisa. */
    private fun of(s: String): String? {
        val t = s.replace(CURRENCY, "")
        if (t.any { it.isLetter() || it.isSurrogate() }) return null
        return t.filter { it.isDigit() }.ifEmpty { null }
    }
}
