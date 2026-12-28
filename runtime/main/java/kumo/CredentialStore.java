package kumo;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.*;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** The caller binds each secret to its own resource, revision and destination through purpose. */
final class CredentialStore {
    private static final SecureRandom RANDOM = new SecureRandom();
    private final SecretKeySpec key;

    CredentialStore(String external) throws IOException {
        if (external == null) throw new IOException("KUMO_CREDENTIAL_KEY required for shared configuration");
        key = externalKey(external);
    }

    private static SecretKeySpec externalKey(String external) throws IOException {
        byte[] bytes;
        try { bytes = Base64.getDecoder().decode(external); }
        catch (IllegalArgumentException bad) { throw new IOException("Invalid credential key"); }
        try {
            if (bytes.length != 32) throw new IOException("Invalid credential key");
            return new SecretKeySpec(bytes, "AES");
        } finally { Arrays.fill(bytes, (byte) 0); }
    }

    CredentialStore(Path data, Map<String, String> env) throws IOException {
        String external = env.get("KUMO_CREDENTIAL_KEY");
        var shared = MysqlCatalog.credentials(data);
        if (shared != null) {
            key = shared.key;
            if (external != null && !key.equals(externalKey(external))) throw new IOException("Credential key mismatch");
            return;
        }
        synchronized (CredentialStore.class) {
            Files.createDirectories(data);
            Path file = data.resolve("credentials.key"), check = data.resolve("credentials.check");
            boolean initialized = Files.exists(check, NOFOLLOW_LINKS);
            if (external != null) {
                key = externalKey(external);
            } else {
                if (!initialized && Files.notExists(file, NOFOLLOW_LINKS)) createKey(file);
                if (!Files.isRegularFile(file, NOFOLLOW_LINKS) || Files.size(file) != 32)
                    throw new IOException("Credential key unavailable");
                byte[] bytes = Files.readAllBytes(file);
                if (bytes.length != 32) throw new IOException("Invalid credential key");
                key = new SecretKeySpec(bytes, "AES");
                Arrays.fill(bytes, (byte) 0);
            }
            String source = external == null ? "local" : "external";
            if (!initialized) Files.writeString(check, seal("kumo:store", source), StandardOpenOption.CREATE_NEW);
            if (!Files.isRegularFile(check, NOFOLLOW_LINKS) || !source.equals(open("kumo:store", Files.readString(check))))
                throw new IOException("Credential key mismatch");
        }
    }

    private static void createKey(Path file) throws IOException {
        if (file.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        } else {
            Files.createFile(file);
            var acl = Files.getFileAttributeView(file, AclFileAttributeView.class, NOFOLLOW_LINKS);
            if (acl == null) throw new IOException("Configure KUMO_CREDENTIAL_KEY on this file system");
            acl.setAcl(List.of(AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(acl.getOwner())
                    .setPermissions(EnumSet.allOf(AclEntryPermission.class)).build()));
        }
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        Files.write(file, bytes, StandardOpenOption.WRITE, StandardOpenOption.SYNC, NOFOLLOW_LINKS);
        Arrays.fill(bytes, (byte) 0);
    }

    private Cipher cipher(int mode, String purpose, byte[] nonce) throws GeneralSecurityException {
        if (purpose == null || purpose.isBlank()) throw new IllegalArgumentException();
        var cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, key, new GCMParameterSpec(128, nonce));
        cipher.updateAAD(purpose.getBytes(UTF_8));
        return cipher;
    }

    String seal(String purpose, String plaintext) throws IOException {
        try {
            byte[] nonce = new byte[12];
            RANDOM.nextBytes(nonce);
            var encrypted = cipher(Cipher.ENCRYPT_MODE, purpose, nonce).doFinal(plaintext.getBytes(UTF_8));
            return Base64.getEncoder().encodeToString(ByteBuffer.allocate(nonce.length + encrypted.length)
                    .put(nonce).put(encrypted).array());
        } catch (GeneralSecurityException bad) {
            throw new IOException("Unable to store credential");
        }
    }

    String open(String purpose, String ciphertext) throws IOException {
        try {
            byte[] bytes = Base64.getDecoder().decode(ciphertext);
            if (bytes.length < 28) throw new IOException("Invalid credential");
            var cipher = cipher(Cipher.DECRYPT_MODE, purpose, Arrays.copyOf(bytes, 12));
            return new String(cipher.doFinal(bytes, 12, bytes.length - 12), UTF_8);
        } catch (IllegalArgumentException | GeneralSecurityException bad) {
            throw new IOException("Credential verification failed");
        }
    }
}
