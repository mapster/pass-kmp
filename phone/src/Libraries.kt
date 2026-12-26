package no.rosbach.pass.phone

import org.apache.sshd.common.util.OsUtils
import org.apache.sshd.common.util.io.PathUtils
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.nio.file.Path
import java.security.Security

/** Prepares Bouncy Castle and MINA SSHD for Android. Called once, before anything else, from `onCreate`. */
internal fun prepareLibraries(filesDir: Path) {
    // Android has a cut-down Bouncy Castle of its own under the same name.
    Security.removeProvider(BouncyCastleProvider.PROVIDER_NAME)
    val _ = Security.addProvider(BouncyCastleProvider())
    OsUtils.setAndroid(true)
    // There is no home directory, and MINA SSHD fails without one. Nothing of ours is there.
    PathUtils.setUserHomeFolderResolver { filesDir }
}
