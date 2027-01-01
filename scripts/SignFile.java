import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.Provider;
import java.security.Security;
import java.security.Signature;
import java.security.cert.Certificate;
import java.util.Arrays;
import java.util.Collections;
import java.util.HexFormat;

/**
 * Signs a file with a key on a PKCS#11 token, for sign-release.sh: RSA with SHA-256, as plain bytes.
 *
 * <p>Usage: java scripts/SignFile.java &lt;pkcs11.cfg&gt; &lt;SHA-256 of the certificate&gt; &lt;file&gt; &lt;signature&gt;
 *
 * <p>The PIN is the first line of its input. It is sent once. The key is that of the certificate, whatever it is called.
 * The signature is only written when it is right.
 */
class SignFile {
    public static void main(String[] arguments) throws Exception {
        if (arguments.length != 4) {
            System.err.println("Usage: java scripts/SignFile.java <pkcs11.cfg> <SHA-256> <file> <signature>");
            System.exit(2);
        }
        Provider provider = Security.getProvider("SunPKCS11").configure(arguments[0]);
        KeyStore store = KeyStore.getInstance("PKCS11", provider);
        char[] pin = firstLine(System.in);
        try {
            store.load(null, pin);
        } finally {
            Arrays.fill(pin, '\0');
        }

        byte[] content = Files.readAllBytes(Path.of(arguments[2]));
        for (String name : Collections.list(store.aliases())) {
            Certificate certificate = store.getCertificate(name);
            if (certificate == null || !store.isKeyEntry(name) || !sha256(certificate).equals(arguments[1])) continue;

            Signature signer = Signature.getInstance("SHA256withRSA", provider);
            signer.initSign((PrivateKey) store.getKey(name, null));
            signer.update(content);
            byte[] signature = signer.sign();

            // Not by the token, but by Java itself.
            Signature check = Signature.getInstance("SHA256withRSA", "SunRsaSign");
            check.initVerify(certificate.getPublicKey());
            check.update(content);
            if (!check.verify(signature)) throw new IllegalStateException("The token made a wrong signature");
            Files.write(Path.of(arguments[3]), signature);
            return;
        }
        throw new IllegalStateException("The token has no key for the certificate " + arguments[1]);
    }

    private static String sha256(Certificate certificate) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(certificate.getEncoded()));
    }

    private static char[] firstLine(InputStream input) throws Exception {
        ByteBuffer line = ByteBuffer.allocate(256);
        for (int next = input.read(); next != -1 && next != '\n'; next = input.read()) line.put((byte) next);
        var characters = StandardCharsets.UTF_8.decode(line.flip());
        char[] result = new char[characters.length()];
        characters.get(result);
        Arrays.fill(line.array(), (byte) 0);
        if (characters.hasArray()) Arrays.fill(characters.array(), '\0');
        return result;
    }
}
