package kumo;

import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.function.Function;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

final class LocalAuthenticationProvider implements AuthenticationProvider {
    private static final SecureRandom RANDOM = new SecureRandom();
    private final Function<String, Password> lookup;
    private final Password dummy;

    LocalAuthenticationProvider(Function<String, Password> lookup, Password dummy) {
        this.lookup = lookup;
        this.dummy = dummy;
    }

    static String randomToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    record Password(String salt, int iterations, String hash) {
        static Password create(String value) {
            if (value == null || value.isBlank() || value.length() < 8 || value.length() > 256
                    || value.chars().anyMatch(Character::isISOControl))
                throw new IllegalArgumentException("密码须为 8 至 256 个字符，不能为纯空白或包含控制字符");
            String salt = randomToken();
            int cost = 600_000;
            return new Password(salt, cost, Base64.getEncoder().encodeToString(derive(value, salt, cost)));
        }

        private static byte[] derive(String input, String salt, int cost) {
            var spec = new PBEKeySpec(input.toCharArray(), Base64.getUrlDecoder().decode(salt), cost, 256);
            try {
                return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException("Password verification unavailable", e);
            } finally {
                spec.clearPassword();
            }
        }

        boolean matches(String input) {
            return MessageDigest.isEqual(Base64.getDecoder().decode(hash), derive(input, salt, iterations));
        }

        @Override public String toString() { return "[redacted]"; }
    }

    @Override public String authenticate(String username, String password) {
        if (password == null || password.length() > 256 || username == null) return null;
        var record = lookup.apply(username);
        boolean valid = (record == null ? dummy : record).matches(password);
        return valid && record != null ? username : null;
    }
}
