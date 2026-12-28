package no.rosbach.pass.app.fill

import no.rosbach.pass.core.site.normalizedHost
import java.text.Normalizer

/**
 * Finds the login form that the user is at. In doubt there is none, as the user can always open the app and copy.
 *
 * **Which fields belong together:** those of the same site, in the same HTML form and window. A node without a host is
 * of the site of the nearest node around it that has one, never of one beside it. A host that [normalizedHost]
 * can't use is no reason to look further out: what is in there belongs to no site, and is left out.
 *
 * A field on a page must say its host itself, as Chromium has it do. One that doesn't is left out, whatever is around
 * it: it is in a frame that is of no site, such as a sandboxed one, where a page shows what others have written. A
 * field with no host around it, and no HTML, is one of the app itself.
 *
 * **What a field is for** is told by, in this order: the hints and `autocomplete`, the type, and then whole words in
 * its names and its label, in English and Norwegian. Words never make a password of a field that shows what is typed,
 * unless Android says that it is a password that is shown. Only a word for a one-time code or the code of a card wins
 * over the type, as such fields often have the type of a password. The names of a password field are also cut at
 * capitals, to tell the old one, the new one and its repetition apart.
 *
 * **One HTML form is never taken for several.** A web view reports all fields of a page as one form when they have none
 * on the page, and those of its frames too. So when a user name is between the passwords, their hints or names must
 * tell what they are, or there is no form.
 *
 * **Which form it is** is told by the focus. When a field has it, the form must have that very field. When something
 * around the fields has it, as a web view, or nothing at all, there must be only one form in there.
 */
class FormReader {
    /** [windows] are the roots of the windows of one screen. Doesn't recurse, so a deep page can't end the app. */
    fun <Id> read(windows: List<FormNode<Id>>): LoginForm<Id>? {
        val groups = LinkedHashMap<GroupKey, MutableList<Field<Id>>>()
        var hasFocus = false
        val left = ArrayDeque<Visit<Id>>()
        for ([i, window] in windows.withIndex().reversed()) {
            left.addLast(Visit(window, GroupKey(i, Site.OfApp, form = null), isInFocus = false))
        }
        while (left.isNotEmpty()) {
            val visit = left.removeLast()
            val node = visit.node
            if (!node.isVisible) continue
            hasFocus = hasFocus || node.isFocused
            val key = keyOf(node, visit.key)
            val isInFocus = visit.isInFocus || node.isFocused
            fieldOf(node, isInFocus)?.let { groups.getOrPut(siteOfField(node, key)) { mutableListOf() } += it }
            for (child in node.children.asReversed()) left.addLast(Visit(child, key, isInFocus))
        }

        val fields = groups.values.flatten()
        val focused = fields.filter { it.isFocused }
        val inFocus = if (hasFocus) fields.filter { it.isInFocus } else fields
        val wanted = focused.ifEmpty { inFocus }.toSet()
        val forms = groups.flatMap { [key, group] ->
            if (group.none { it in wanted }) return@flatMap emptyList()
            when (val site = key.site) {
                Site.Unusable -> emptyList()
                Site.OfApp -> formsOf(group, key.form != null, host = null, isSecure = null)
                is Site.Web -> formsOf(group, key.form != null, site.host, site.isSecure)
            }
        }
        if (focused.isEmpty()) return forms.singleOrNull { form -> wanted.any { form.has(it.id) } }
        return forms.singleOrNull { form -> focused.all { form.has(it.id) } }
    }

    private class Visit<Id>(val node: FormNode<Id>, val key: GroupKey, val isInFocus: Boolean)

    /**
     * [form] is the HTML form, which is compared by identity. It is also there for a frame of another site in it, as a
     * web view reports the fields of both side by side.
     */
    private data class GroupKey(val window: Int, val site: Site, val form: FormNode<*>?)

    private sealed interface Site {
        data object OfApp : Site
        data object Unusable : Site
        data class Web(val host: String, val isSecure: Boolean?) : Site
    }

    private fun keyOf(node: FormNode<*>, around: GroupKey): GroupKey {
        val site = when {
            // Most fields say the same as the page around them, and there can be thousands.
            node.host != null && node.isSecure == (around.site as? Site.Web)?.isSecure &&
                node.host == (around.site as? Site.Web)?.host -> around.site
            node.host != null -> normalizedHost(node.host)?.let { Site.Web(it, node.isSecure) } ?: Site.Unusable
            // A page without a host, such as a `data:` address. It isn't of the site around it.
            node.isSecure != null -> Site.Unusable
            // A page that doesn't say which site it is isn't the app.
            node.htmlTag != null && around.site == Site.OfApp -> Site.Unusable
            else -> around.site
        }
        val form = if (node.htmlTag.equals("form", ignoreCase = true)) node else around.form
        return if (site == around.site && form === around.form) around else GroupKey(around.window, site, form)
    }

    private fun siteOfField(node: FormNode<*>, key: GroupKey): GroupKey =
        if (node.host == null && key.site is Site.Web) key.copy(site = Site.Unusable) else key

    private enum class Role {
        /** May be a user name when it is before a password. */
        TEXT,
        USERNAME,
        PASSWORD,

        /** What is typed into it can be read, and it seems to be a password. */
        SHOWN_PASSWORD,

        /** Certainly neither a user name nor a password. */
        OTHER,
    }

    /** What tells that a field is for a user name. The later, the better. */
    private enum class Evidence { POSITION, COMMON_WORD, WORDS, TYPE, EMAIL_HINT, USERNAME_HINT }

    private enum class Purpose { CURRENT, NEW, UNKNOWN }

    /** Compared by identity. */
    private class Field<Id>(
        val id: Id,
        val text: String?,
        val isFocused: Boolean,
        val isInFocus: Boolean,
        val kind: FieldKind,
    ) {
        val isPassword get() = kind.role == Role.PASSWORD
        val isUsername get() = kind.role == Role.USERNAME
        val isNew get() = kind.purpose == Purpose.NEW

        fun asRepetition(): Field<Id> {
            val repetition = FieldKind(kind.role, kind.evidence, kind.purpose, isRepetition = true)
            return Field(id, text, isFocused, isInFocus, repetition)
        }
    }

    private class FieldKind(
        val role: Role,
        val evidence: Evidence = Evidence.POSITION,
        val purpose: Purpose = Purpose.UNKNOWN,
        val isRepetition: Boolean = false,
        /** Named `password2` or the like, which repeats a new one that is right before it. */
        val isSecond: Boolean = false,
    )

    private fun <Id> fieldOf(node: FormNode<Id>, isInFocus: Boolean): Field<Id>? {
        val id = node.id ?: return null
        val kind = (if (node.htmlTag != null) htmlKind(node) else nativeKind(node)) ?: return null
        return Field(id, node.text, node.isFocused, isInFocus, kind)
    }

    private fun htmlKind(node: FormNode<*>): FieldKind? {
        val tag = node.htmlTag?.lowercase()
        if (tag == "textarea") return FieldKind(Role.OTHER)
        if (tag != "input") return null
        val type = when (node.attribute("type")?.trim()?.lowercase()) {
            null, "" -> if (node.inputType == 0) FieldType.TEXT else nativeType(node.inputType) ?: return null
            "text", "tel", "number" -> FieldType.TEXT
            "email" -> FieldType.EMAIL
            "password" -> FieldType.PASSWORD
            // Chromium gives a `textarea` like this.
            "search", "url", "textarea" -> FieldType.OTHER
            else -> return null
        }
        return kindOf(node, type)
    }

    private fun nativeKind(node: FormNode<*>): FieldKind? {
        // Compose has fields with only a hint.
        if (node.inputType == 0) return if (node.hints.isEmpty()) null else kindOf(node, FieldType.OTHER)
        return kindOf(node, nativeType(node.inputType) ?: return null)
    }

    private enum class FieldType { TEXT, EMAIL, PASSWORD, SHOWN_PASSWORD, NUMBER_PASSWORD, OTHER }

    private fun nativeType(inputType: Int): FieldType? {
        val variation = inputType and MASK_VARIATION
        return when (inputType and MASK_CLASS) {
            CLASS_TEXT -> when (variation) {
                TEXT_EMAIL, TEXT_WEB_EMAIL -> FieldType.EMAIL
                TEXT_PASSWORD, TEXT_WEB_PASSWORD -> FieldType.PASSWORD
                TEXT_VISIBLE_PASSWORD -> FieldType.SHOWN_PASSWORD
                TEXT_URI, TEXT_SUBJECT, TEXT_SHORT_MESSAGE, TEXT_LONG_MESSAGE, TEXT_ADDRESS, TEXT_FILTER,
                -> FieldType.OTHER
                else -> FieldType.TEXT
            }
            CLASS_NUMBER -> if (variation == NUMBER_PASSWORD) FieldType.NUMBER_PASSWORD else FieldType.TEXT
            CLASS_PHONE -> FieldType.TEXT
            else -> null
        }
    }

    private fun kindOf(node: FormNode<*>, type: FieldType): FieldKind {
        val words = wordsOf(node)
        val hints = (node.hints + node.attribute("autocomplete")?.split(' ').orEmpty())
            // A page chooses the name of a section freely.
            .filterNot { it.trimStart().startsWith("section-", ignoreCase = true) }
            .map { hint -> hint.take(MAX_NAME).filter { it.isLetterOrDigit() }.lowercase() }
        // With [hinted], the names only tell whether it is a repetition.
        fun password(hinted: Purpose? = null): FieldKind {
            val names = namesOf(node)
            val all = words + names.flatMap(::withPairs)
            return FieldKind(
                Role.PASSWORD, purpose = hinted ?: purposeOf(all), isRepetition = all.any(REPEAT),
                isSecond = names.any { it.size > 1 && it.last() == "2" && it[it.size - 2] in PASSWORD_NAMES },
            )
        }
        return when {
            hints.any { hint -> CODE_HINTS.any { it in hint } || NEVER_HINTS.any(hint::startsWith) } ->
                FieldKind(Role.OTHER)
            "currentpassword" in hints -> password(Purpose.CURRENT)
            "newpassword" in hints -> password(Purpose.NEW)
            hints.any(PASSWORD_HINTS) -> password()
            hints.any(USERNAME_HINTS) -> FieldKind(Role.USERNAME, Evidence.USERNAME_HINT)
            hints.any(EMAIL_HINTS) -> FieldKind(Role.USERNAME, Evidence.EMAIL_HINT)
            hints.any(OTHER_HINTS) || type == FieldType.OTHER || words.any(NEVER) -> FieldKind(Role.OTHER)
            type == FieldType.PASSWORD ->
                if (words.any(CODES) && !words.any(PASSWORDS)) FieldKind(Role.OTHER) else password()
            type == FieldType.EMAIL -> FieldKind(Role.USERNAME, Evidence.TYPE)
            words.any(PLAIN_TEXT) -> FieldKind(Role.OTHER)
            // Otherwise it is a PIN, or a field that uses this type to get no suggestions from the keyboard.
            (type == FieldType.NUMBER_PASSWORD || type == FieldType.SHOWN_PASSWORD) && words.any(PASSWORDS) ->
                password()
            type == FieldType.NUMBER_PASSWORD -> FieldKind(Role.OTHER)
            words.any(PASSWORDS) -> FieldKind(Role.SHOWN_PASSWORD)
            words.any(USERNAMES) -> FieldKind(Role.USERNAME, Evidence.WORDS)
            words.any(CODES) || words.any(PERSONAL) -> FieldKind(Role.OTHER)
            words.any(COMMON) -> FieldKind(Role.USERNAME, Evidence.COMMON_WORD)
            else -> FieldKind(Role.TEXT)
        }
    }

    private fun purposeOf(words: Set<String>): Purpose {
        val isNew = words.any(NEW) && ONCE_MORE !in words
        val isCurrent = words.any(CURRENT)
        return when {
            isNew == isCurrent -> Purpose.UNKNOWN
            isNew -> Purpose.NEW
            else -> Purpose.CURRENT
        }
    }

    /**
     * The forms in [group]. An app, or a page without HTML forms, may have a login and a new account with nothing
     * between them. They are only told apart when each has its user name first, and they are of different kinds.
     */
    private fun <Id> formsOf(
        group: List<Field<Id>>,
        isInHtmlForm: Boolean,
        host: String?,
        isSecure: Boolean?,
    ): List<LoginForm<Id>> {
        if (group.none { it.isPassword }) return listOfNotNull(usernameOnly(group, host, isSecure))
        val parts = if (isInHtmlForm) listOf(group) else partsOf(group)
        if (parts.size > 1) {
            val forms = parts.mapNotNull { passwordForm(it, host, isSecure) }
            val areDifferent = forms.size == parts.size && forms.distinctBy { it.kind }.size == forms.size
            if (areDifferent && parts.all(::beginsWithUsername)) return forms
        }
        return listOfNotNull(passwordForm(group, host, isSecure))
    }

    /** [group], cut before each user name that is between two passwords. */
    private fun <Id> partsOf(group: List<Field<Id>>): List<List<Field<Id>>> {
        val lastPassword = group.indexOfLast { it.isPassword }
        val parts = mutableListOf(mutableListOf<Field<Id>>())
        var hasPassword = false
        for ([i, field] in group.withIndex()) {
            if (hasPassword && field.isUsername && i < lastPassword) {
                parts += mutableListOf<Field<Id>>()
                hasPassword = false
            }
            parts.last() += field
            hasPassword = hasPassword || field.isPassword
        }
        return parts
    }

    /** Not when its first password repeats one that must be further up. */
    private fun beginsWithUsername(part: List<Field<*>>): Boolean {
        val firstPassword = part.indexOfFirst { it.isPassword }
        return part.take(firstPassword).any { it.isUsername } && !part[firstPassword].kind.isRepetition
    }

    private fun <Id> usernameOnly(group: List<Field<Id>>, host: String?, isSecure: Boolean?): LoginForm<Id>? {
        if (group.any { it.kind.role == Role.SHOWN_PASSWORD }) return null
        val username = group.singleOrNull { it.kind.evidence == Evidence.USERNAME_HINT }
            // With other fields, somebody only wants to know the address.
            ?: group.singleOrNull()?.takeIf { it.kind.evidence == Evidence.EMAIL_HINT }
            ?: return null
        return LoginForm(FormKind.USERNAME_ONLY, host, isSecure, username.id, null, emptyList(), username.typed())
    }

    /** [part] has at least one password. */
    private fun <Id> passwordForm(part: List<Field<Id>>, host: String?, isSecure: Boolean?): LoginForm<Id>? {
        val fields = part.mapIndexed { i, field ->
            val isRepetition = field.kind.isSecond && i > 0 && part[i - 1].isNew
            if (isRepetition) field.asRepetition() else field
        }
        val [password, newPasswords] = divide(fields) ?: return null
        val kind = when {
            newPasswords.isEmpty() -> FormKind.LOGIN
            password == null -> FormKind.NEW_PASSWORD
            else -> FormKind.CHANGE_PASSWORD
        }
        val username = usernameIn(fields, kind)
        return LoginForm(
            kind, host, isSecure, username?.id, password?.id, newPasswords.map { it.id }, username?.typed(),
            password?.typedSecret(), newPasswords.firstNotNullOfOrNull { it.typedSecret() },
        )
    }

    /**
     * The password that is used until now, and the new one with its repetition, among [fields]. Null when that isn't
     * clear. With a user name between the passwords, it may also be a login and a new account.
     */
    private fun <Id> divide(fields: List<Field<Id>>): Pair<Field<Id>?, List<Field<Id>>>? {
        val passwords = fields.filter { it.isPassword }
        if (passwords.size > MAX_PASSWORDS) return null
        val first = passwords.first()
        val before = fields.takeWhile { it !== first }
        val isInterrupted = fields.drop(before.size).takeWhile { it !== passwords.last() }.any { it.isUsername }

        val current = passwords.filter { it.kind.purpose == Purpose.CURRENT }
        if (current.size > 1) return null
        if (current.isNotEmpty()) {
            val mayBeTwo = isInterrupted && (current.single() !== first || before.any(::mayBeUsername))
            return divideAround(current.single(), passwords, mayBeTwo)
        }

        val rest = passwords.drop(1)
        val isFirstNew = first.isNew
        return when (rest.size) {
            0 -> if (isFirstNew) null to passwords else first to emptyList()
            1 -> {
                val second = rest.single().kind
                val isSecondNew = rest.single().isNew
                when {
                    second.isRepetition || isFirstNew && isSecondNew -> null to passwords
                    isInterrupted -> null
                    isSecondNew -> first to rest
                    // The second may be the one that is used until now.
                    isFirstNew -> null
                    else -> null to passwords
                }
            }
            // The current one, the new one, and its repetition.
            else -> {
                val isClear = areNew(rest) || rest.none { it.isNew }
                if (isInterrupted || isFirstNew || rest.first().kind.isRepetition || !isClear) null else first to rest
            }
        }
    }

    private fun mayBeUsername(field: Field<*>): Boolean = field.isUsername || field.kind.role == Role.TEXT

    /**
     * Whether something says so for all of [passwords]. A repetition says it for the one before it too, and there must
     * be one before it.
     */
    private fun areNew(passwords: List<Field<*>>): Boolean = when {
        passwords.firstOrNull()?.kind?.isRepetition == true -> false
        else -> passwords.all { it.isNew } || passwords.size == 2 && passwords.last().kind.isRepetition
    }

    /**
     * As [divide], when [current] is known. The others must be new ones, or one and its repetition. If nothing says
     * that any of them is new, it is a login with something else after it, which isn't part of the form.
     */
    private fun <Id> divideAround(
        current: Field<Id>,
        passwords: List<Field<Id>>,
        mayBeTwo: Boolean,
    ): Pair<Field<Id>?, List<Field<Id>>>? {
        val before = passwords.takeWhile { it !== current }
        val after = passwords.drop(before.size + 1)
        val isChange = before.all { it.isNew } && areNew(after)
        return when {
            before.isEmpty() && (after.isEmpty() || !isChange && after.none { it.isNew }) -> current to emptyList()
            isChange && !mayBeTwo -> current to before + after
            else -> null
        }
    }

    /** The field with the best evidence before the password, and of those the last one. */
    private fun <Id> usernameIn(fields: List<Field<Id>>, kind: FormKind): Field<Id>? {
        val before = fields.takeWhile { !it.isPassword }
        val after = fields.drop(before.size)
        return before.asReversed().filter { it.isUsername }.maxByOrNull { it.kind.evidence }
            // After a login, it is more likely something else, such as a newsletter.
            ?: after.filter { it.isUsername && it.kind.evidence > Evidence.COMMON_WORD }
                .maxByOrNull { it.kind.evidence }.takeIf { kind == FormKind.NEW_PASSWORD }
            // Before a change, it may be anything about the user.
            ?: before.lastOrNull { it.kind.role == Role.TEXT }.takeIf { kind != FormKind.CHANGE_PASSWORD }
    }

    private fun Field<*>.typed(): String? = text?.takeUnless { it.isBlank() }

    /** Exactly as it is, as spaces count too. */
    private fun Field<*>.typedSecret(): String? = text?.takeUnless { it.isEmpty() }

    private fun <Id> LoginForm<Id>.has(id: Id): Boolean = id == username || id == password || id in newPasswords

    private fun FormNode<*>.attribute(name: String): String? =
        htmlAttributes[name] ?: htmlAttributes.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

    /**
     * The words in the names and the label of [node], in lower case and without the digits at their end. Two that
     * follow each other are there as one too, so `e-post` is also `epost`. A name such as `userAgent` stays one word.
     */
    private fun wordsOf(node: FormNode<*>): Set<String> {
        val words = HashSet<String>()
        for (text in NAME_ATTRIBUTES.map { node.attribute(it) } + node.idEntry + node.label) {
            // A page can write any amount.
            val start = text?.take(MAX_NAME) ?: continue
            val parts = Normalizer.normalize(start, Normalizer.Form.NFC).lowercase()
                .split(NO_WORD).map { part -> part.trimEnd { it.isDigit() } }.filter { it.isNotEmpty() }
            words += withPairs(parts)
        }
        return words
    }

    /**
     * The parts of each name and ID of [node], in lower case, also cut at capitals and between letters and digits. Only
     * for what is known to be a password: otherwise `userAgent` would be about a user.
     */
    private fun namesOf(node: FormNode<*>): List<List<String>> =
        listOfNotNull(node.attribute("name"), node.attribute("id"), node.idEntry).map { name ->
            val start = Normalizer.normalize(name.take(MAX_NAME), Normalizer.Form.NFC)
            NAME_PART.findAll(start).map { it.value.lowercase() }.toList()
        }

    /** [parts], and each two that follow each other as one. */
    private fun withPairs(parts: List<String>): List<String> = parts + parts.zipWithNext { one, next -> one + next }

    private fun Collection<String>.any(of: Set<String>): Boolean = any { it in of }

    private companion object {
        /** The current one, the new one, and its repetition. */
        const val MAX_PASSWORDS = 3
        const val MAX_NAME = 200

        /** With [Normalizer], letters such as `å` are one character. */
        val NO_WORD = Regex("[^\\p{L}\\p{N}]+")

        /** `txt`, `NEW`, `Password` and `2` in `txtNEWPassword2`. */
        val NAME_PART = Regex("\\p{Lu}+(?!\\p{Ll})|\\p{Lu}?[^\\P{L}\\p{Lu}]+|\\p{N}+")
        val NAME_ATTRIBUTES = listOf("name", "id", "label", "placeholder", "aria-label")

        // Hints, in lower case and with only letters and digits.
        /** Anywhere in a hint, as in `smsOTPCode`. */
        val CODE_HINTS = listOf("onetimecode", "otp")

        /** At the start of a hint, whatever other hints there are. */
        val NEVER_HINTS = listOf("cc", "creditcard", "giftcard", "wifipassword")
        val PASSWORD_HINTS = setOf("password", "passwordauto")
        val USERNAME_HINTS = setOf("username", "newusername")
        val EMAIL_HINTS = setOf("email", "emailaddress")
        val OTHER_HINTS = setOf(
            "name", "personname", "givenname", "additionalname", "familyname", "nickname", "honorificprefix",
            "honorificsuffix", "organization", "organizationtitle", "streetaddress", "postaladdress", "postalcode",
            "addressline1", "addressline2", "addressline3", "addresslevel1", "addresslevel2", "country", "countryname",
            "bday", "birthdatefull", "sex", "gender", "url", "language", "transactionamount", "upivpa", "promocode",
        )

        // Words. Those that would be two are written as one.
        /** Whatever type the field has. */
        val NEVER = setOf(
            "otp", "totp", "mfa", "2fa", "onetime", "engangskode", "engangspassord", "cvc", "cvv", "csc", "captcha",
        )

        /** Only when the type doesn't say that it is an e-mail address or a password. */
        val PLAIN_TEXT = setOf(
            "q", "search", "query", "søk", "søke", "message", "melding", "chat", "comment", "kommentar", "useragent",
        )

        /** Unless there is a word for a password or a user name too. */
        val CODES = setOf(
            "code", "kode", "pin", "pincode", "pinkode", "passcode", "sikkerhetskode", "bekreftelseskode", "card",
            "kort", "cardnumber", "kortnummer",
        )
        val PERSONAL = setOf(
            "firstname", "lastname", "fullname", "surname", "fornavn", "etternavn", "address", "adresse", "city",
            "country", "land", "zip", "postnummer", "company", "firma",
        )
        val PASSWORD_NAMES = listOf("password", "passwd", "pwd", "pass", "passord")

        /** [words], and each with a word for a password before or after it, as `oldPwd` stays one word. */
        fun withPassword(vararg words: String): Set<String> =
            words.toSet() + words.flatMap { word -> PASSWORD_NAMES.flatMap { listOf(word + it, it + word) } }

        val NEW = withPassword("new", "choose", "create", "nytt", "velg", "opprett")
        val CURRENT = withPassword(
            "current", "old", "existing", "nåværende", "noverande", "gjeldende", "gammelt",
        )

        /** "På nytt", which isn't about a new one. */
        const val ONCE_MORE = "pånytt"
        val REPEAT = withPassword(
            "confirm", "confirmation", "repeat", "again", "retype", "reenter", "verify", "bekreft", "gjenta", "igjen",
        ) + ONCE_MORE
        val PASSWORDS = PASSWORD_NAMES.toSet() + "passphrase" + "passordet" +
            (NEW + CURRENT + REPEAT).filter { word -> PASSWORD_NAMES.any { it in word } }

        val USERNAMES = setOf(
            "username", "userid", "login", "loginid", "loginname", "email", "emailaddress", "mail", "brukernavn",
            "brukernamn", "brukarnamn", "brukerid", "epost", "epostadresse", "kundenummer", "medlemsnummer",
            "fødselsnummer", "personnummer",
        )

        /** Any field about a user may have it in its name, as `user[company]`. */
        val COMMON = setOf("user", "bruker")

        // Android's `InputType`.
        const val MASK_CLASS = 0xf
        const val MASK_VARIATION = 0xff0
        const val CLASS_TEXT = 0x1
        const val CLASS_NUMBER = 0x2
        const val CLASS_PHONE = 0x3
        const val TEXT_URI = 0x10
        const val TEXT_EMAIL = 0x20
        const val TEXT_SUBJECT = 0x30
        const val TEXT_SHORT_MESSAGE = 0x40
        const val TEXT_LONG_MESSAGE = 0x50
        const val TEXT_ADDRESS = 0x70
        const val TEXT_PASSWORD = 0x80
        const val TEXT_VISIBLE_PASSWORD = 0x90
        const val TEXT_FILTER = 0xb0
        const val TEXT_WEB_EMAIL = 0xd0
        const val TEXT_WEB_PASSWORD = 0xe0
        const val NUMBER_PASSWORD = 0x10
    }
}
