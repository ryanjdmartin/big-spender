package com.publabs.bigspender.domain.ingest

import com.publabs.bigspender.data.entity.Account
import com.publabs.bigspender.data.model.AccountType
import com.publabs.bigspender.data.model.Institution

/**
 * Matches a free-text account clue ("CIBC Visa ending 1234", "TD chequing") to one of the
 * household's accounts by last four digits, institution, account type / card network and name.
 * Returns null when nothing matches well or two accounts match equally: the user picks then.
 */
object AccountResolver {
    private const val MIN_SCORE = 2.5
    private const val MIN_MARGIN = 1.0

    fun resolve(hint: String?, accounts: List<Account>): Account? {
        val text = hint?.lowercase()?.trim().orEmpty()
        if (text.isEmpty()) return null
        // A clue that names a bank the household has no account with matches nothing.
        if (institutionIn(text) == null && OTHER_BANKS.containsMatchIn(text)) return null
        val scored = accounts
            .filter { !it.archived && !it.deleted }
            .map { it to score(text, it) }
            .filter { it.second >= MIN_SCORE }
            .sortedByDescending { it.second }
        val best = scored.firstOrNull() ?: return null
        val runnerUp = scored.getOrNull(1)
        if (runnerUp != null && best.second - runnerUp.second < MIN_MARGIN) return null
        return best.first
    }

    /** Which institution a text names, if any (also used by the reconciliation detectors). */
    fun institutionIn(text: String): Institution? {
        val lower = text.lowercase()
        return INSTITUTION_WORDS.entries.firstOrNull { (_, patterns) -> patterns.any { it.containsMatchIn(lower) } }?.key
    }

    internal fun score(text: String, account: Account): Double {
        var score = 0.0
        val last4 = account.last4?.trim().orEmpty()
        if (last4.isNotEmpty() && Regex("(?<!\\d)${Regex.escape(last4)}(?!\\d)").containsMatchIn(text)) score += 5.0

        val named = institutionIn(text)
        if (named != null) score += if (named == account.institution) 3.0 else -4.0

        val name = account.name.lowercase().trim()
        if (name.isNotEmpty() && text.contains(name)) {
            score += 3.0
        } else {
            val nameTokens = name.split(Regex("[^a-z0-9]+")).filter { it.length >= 2 }
            if (nameTokens.isNotEmpty()) {
                score += 2.0 * nameTokens.count { Regex("\\b${Regex.escape(it)}\\b").containsMatchIn(text) } / nameTokens.size
            }
        }

        val typeWords = TYPE_WORDS[account.type].orEmpty()
        if (typeWords.any { it.containsMatchIn(text) }) score += 1.5
        // A clue that clearly names another kind of account counts against this one.
        val otherType = TYPE_WORDS.entries.any { (type, words) ->
            type != account.type && words.any { it.containsMatchIn(text) }
        }
        if (otherType && typeWords.none { it.containsMatchIn(text) }) score -= 2.0
        return score
    }

    private val INSTITUTION_WORDS: Map<Institution, List<Regex>> = mapOf(
        Institution.CIBC to listOf(Regex("\\bcibc\\b"), Regex("imperial bank")),
        Institution.BMO to listOf(Regex("\\bbmo\\b"), Regex("bank of montreal")),
        Institution.TD to listOf(Regex("\\btd\\b"), Regex("toronto.dominion"), Regex("canada trust")),
        Institution.SCOTIABANK to listOf(Regex("scotia")),
    )

    private val OTHER_BANKS = Regex(
        "\\b(rbc|royal bank|tangerine|simplii|amex|american express|capital one|pc financial|desjardins|" +
            "national bank|hsbc|eq bank|wealthsimple|mbna|rogers bank|canadian tire)\\b",
    )

    private val TYPE_WORDS: Map<AccountType, List<Regex>> = mapOf(
        AccountType.CREDIT_CARD to listOf(
            Regex("\\bvisa\\b(?! debit)"), Regex("master ?card"), Regex("\\bm/?c\\b"), Regex("\\bamex\\b"),
            Regex("credit card"),
        ),
        AccountType.CHEQUING to listOf(Regex("che(qu|ck)ing"), Regex("\\bdebit\\b"), Regex("everyday")),
        AccountType.SAVINGS to listOf(Regex("\\bsavings?\\b")),
    )
}
