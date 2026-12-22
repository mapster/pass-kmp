# gpg compatibility fixtures

**These are throwaway keys without a passphrase, for tests only.** The secret key is public, so never encrypt anything
real to it.

Generated with gpg 2.4.8 by `scripts/generate-gpg-fixtures.sh`. Don't edit the files by hand; run the script if they
must change.

| File | Content |
|---|---|
| `test-secret-key.asc`, `test-public-key.asc` | RSA-2048 key with an encryption subkey, `pass-kmp test <test@example.invalid>` |
| `other-public-key.asc` | RSA-2048 key with an encryption subkey, `other <other@example.invalid>`; its secret key was discarded |
| `entry.txt` | The plaintext of every `entry-*` file |
| `entry-binary.gpg` | Encrypted to the test key |
| `entry-armored.asc` | The same, with ASCII armor |
| `entry-hidden-recipient.gpg` | Encrypted to the test key, without its key ID (`--throw-keyids`) |
| `entry-two-recipients.gpg` | Encrypted to the other key, then the test key |

All messages use gpg's default settings, so the content is compressed.
