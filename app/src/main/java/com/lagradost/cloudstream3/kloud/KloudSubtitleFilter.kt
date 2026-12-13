package com.lagradost.cloudstream3.kloud

/**
 * Kloud subtitle profanity filter: vulgar words in text
 * subtitle cues are replaced with a fixed "****".
 *
 * Word-boundary aware and case-insensitive, so innocent words
 * that merely contain a listed substring ("class", "bass",
 * "Scunthorpe", "sexton", "cocktail", "assassin") are never
 * touched. Hyphenated compounds match per part
 * ("mother-fucker" -> "mother-****").
 *
 * Text cues only: PGS/image subtitles have no text to filter.
 */
object KloudSubtitleFilter {

    private val words = listOf(
        // f-word family
        "fuck", "fucks", "fucked", "fucking", "fucker", "fuckers",
        "fuckin", "fuckface", "fuckhead", "fuckwit", "fuckboy",
        "motherfucker", "motherfuckers", "motherfucking",
        "clusterfuck", "fuckup", "fuckups",
        // s-word family
        "shit", "shits", "shitty", "shithead", "shitheads",
        "shitface", "shitbag", "bullshit", "bullshits",
        "horseshit", "dipshit", "shitless", "shitting",
        // b-words
        "bitch", "bitches", "bitchy", "bitching",
        "bastard", "bastards",
        // a-words
        "asshole", "assholes", "ass", "asses", "arse", "arsehole",
        "dumbass", "jackass", "smartass", "fatass", "badass",
        // sex / body vulgar (Karthi explicitly listed "sex")
        "sex", "sexual", "sexually", "sexy",
        "dick", "dicks", "dickhead", "dickheads",
        "cock", "cocks", "cocksucker", "cocksuckers",
        "pussy", "pussies",
        "cunt", "cunts",
        "tits", "titties", "boobs",
        "penis", "vagina",
        "orgasm", "orgasms", "masturbate", "masturbating",
        "masturbation", "erection", "boner", "hardon",
        "blowjob", "blowjobs", "handjob", "handjobs",
        "cum", "cumming", "jizz", "semen",
        "porn", "porno", "pornography",
        "rape", "raped", "rapist", "rapists", "raping",
        "molest", "molested", "molester",
        "pedophile", "paedophile",
        // slurs / insults commonly censored for kids
        "whore", "whores", "slut", "sluts", "slutty",
        "hooker", "hookers", "prostitute", "prostitutes",
        "nigger", "niggers", "nigga", "niggas",
        "faggot", "faggots", "fag", "fags",
        "retard", "retards", "retarded",
        "damn", "damned", "goddamn", "goddamned",
        "hell", // mild, but commonly filtered for kids
        "piss", "pissed", "pissing", "pissoff",
        "wanker", "wankers", "wank", "wanking",
        "tosser", "bollocks", "bugger", "buggers",
        "prick", "pricks", "twat", "twats",
        "douche", "douchebag", "douchebags",
        "scumbag", "scumbags", "sleazebag",
        "pervert", "perverts", "perverted",
        "horny", "kinky", "fetish",
        "nude", "nudes", "naked",
        // Tamil transliterated vulgar (common in subs/dialogue)
        "thevdiya", "thevidiya", "thevdiyaa",
        "otha", "ommala", "koothi", "sunni", "poolu",
        "mayiru", "punda", "baadu", "thayoli", "soothu",
        "kenachuruken", "oombuda", "oombudaa"
    )

    private val pattern: Regex = Regex(
        "\\b(?:" + words.sortedByDescending { it.length }
            .joinToString("|") { Regex.escape(it) } + ")\\b",
        RegexOption.IGNORE_CASE
    )

    /** Replace every listed vulgar word with a fixed "****". */
    fun filter(text: String): String {
        if (text.isEmpty()) return text
        return pattern.replace(text, "****")
    }
}
