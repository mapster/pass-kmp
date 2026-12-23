package no.rosbach.pass.git

/** Who commits are made by. */
data class CommitIdentity(val name: String, val email: String) {
    companion object {
        private val EMAIL = Regex("[^@\\s<>\\p{Cntrl}]+@[^@\\s<>\\p{Cntrl}]+")

        /**
         * Reads an OpenPGP user ID, by convention `Name (comment) <email>`. The comment stays in the name. An email
         * alone is also used as the name, since git needs one. Null without an email.
         *
         * Line breaks, other control characters, `<` and `>` would break a commit, and are dropped from the name.
         */
        fun fromUserId(userId: String): CommitIdentity? {
            val trimmed = userId.trim()
            if (EMAIL.matches(trimmed)) return CommitIdentity(trimmed, trimmed)
            if (!trimmed.endsWith('>')) return null

            val email = trimmed.substringAfterLast('<', missingDelimiterValue = "").removeSuffix(">")
            if (!EMAIL.matches(email)) return null
            val name = trimmed.substringBeforeLast('<').filterNot { it.isISOControl() || it == '<' || it == '>' }.trim()
            return CommitIdentity(name.ifEmpty { email }, email)
        }
    }
}
