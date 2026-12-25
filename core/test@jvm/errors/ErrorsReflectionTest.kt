package no.rosbach.pass.core.errors

import java.lang.reflect.Modifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Structural rules for error leaves, checked with Java reflection (kotlin-reflect isn't on the classpath).
 * Every leaf must be listed here; [ErrorsTest]'s exhaustive `when`s catch leaves added to a set.
 */
class ErrorsReflectionTest {
    private val leaves: List<Class<*>> = listOf(
        InvalidEntryName::class.java,
        EntryNotFound::class.java,
        EntryAlreadyExists::class.java,
        EntryChanged::class.java,
        NameTooSimilar::class.java,
        OtherRecipients::class.java,
        NoGpgId::class.java,
        StoreIoFailure::class.java,
        NotChanged::class.java,
        AppFileUnusable::class.java,
        KeyChanged::class.java,
        FieldMissing::class.java,
        ClipboardBusy::class.java,
        CardUnavailable::class.java,
        CardStatusError::class.java,
        MalformedCardData::class.java,
        WrongPin::class.java,
        PinBlocked::class.java,
        PinTooLong::class.java,
        PinKdfUnsupported::class.java,
        PinEntryCancelled::class.java,
        NoMatchingKey::class.java,
        IntegrityCheckFailed::class.java,
        NotIntegrityProtected::class.java,
        UnsupportedMessage::class.java,
        MalformedMessage::class.java,
        RecipientNotFound::class.java,
        RecipientUntrusted::class.java,
        RecipientExpired::class.java,
        RecipientRevoked::class.java,
        NoAuthenticationKey::class.java,
        UnsupportedCardKey::class.java,
        UnsupportedRemote::class.java,
        GitIoFailure::class.java,
        RemoteUnreachable::class.java,
        UnknownHostKey::class.java,
        HostKeyChanged::class.java,
        AuthenticationRejected::class.java,
        AuthenticationTimedOut::class.java,
        RemoteRejected::class.java,
        CloneTargetNotEmpty::class.java,
        RemoteHasNoBranch::class.java,
        UnrepresentableNames::class.java,
        NotAClone::class.java,
        RemoteHistoryRewritten::class.java,
        FilesChangedOutside::class.java,
    )

    private val errorsPackage = "no.rosbach.pass.core.errors"

    private fun declares(c: Class<*>, name: String, vararg params: Class<*>) =
        runCatching { c.getDeclaredMethod(name, *params) }.isSuccess

    private fun isDataClassOrObject(c: Class<*>): Boolean {
        val valueMembers = declares(c, "equals", Any::class.java) &&
            declares(c, "hashCode") && declares(c, "toString")
        val isObject = c.declaredFields.any { it.name == "INSTANCE" && Modifier.isStatic(it.modifiers) }
        // With a value class parameter, such as Fingerprint, the compiler names it `copy-<hash>`.
        val isDataClass = c.declaredMethods.any { it.name == "copy" || it.name.startsWith("copy-") } &&
            c.declaredMethods.any { it.name == "component1" }
        return valueMembers && (isObject || isDataClass)
    }

    @Test
    fun `every leaf is a final data class or data object`() {
        for (c in leaves) {
            assertTrue(Modifier.isFinal(c.modifiers), "${c.simpleName} must be final")
            assertTrue(isDataClassOrObject(c), "${c.simpleName} must be a data class or data object")
        }
    }

    @Test
    fun `every leaf extends only Any`() {
        for (c in leaves) assertEquals(Any::class.java, c.superclass, c.simpleName)
    }

    @Test
    fun `every leaf implements only sealed interfaces from the errors package`() {
        for (c in leaves) {
            for (i in c.interfaces) {
                assertEquals(errorsPackage, i.packageName, "${c.simpleName} implements ${i.name}")
                assertTrue(i.isInterface, i.name)
                assertTrue(i.isSealed, "${i.name} must be sealed")
                assertTrue(i.declaredMethods.isEmpty(), "${i.name} must be member-less")
            }
        }
    }

    @Test
    fun `no leaf has type parameters`() {
        for (c in leaves) assertTrue(c.typeParameters.isEmpty(), c.simpleName)
    }

    @Test
    fun `no leaf holds CharArray, ByteArray or Throwable`() {
        val forbidden = listOf(CharArray::class.java, ByteArray::class.java, Throwable::class.java)
        for (c in leaves) {
            for (f in c.declaredFields.filterNot { Modifier.isStatic(it.modifiers) }) {
                assertTrue(
                    forbidden.none { it.isAssignableFrom(f.type) },
                    "${c.simpleName}.${f.name} has forbidden type ${f.type.name}",
                )
            }
        }
    }
}
