package cn.edu.sunshine.ticketbooking.auth;

import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

final class PasswordHashes {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int ITERATIONS = 600_000;
    private static final int KEY_BITS = 256;
    private static final String DUMMY_HASH = hash("dummy-account-password");

    private PasswordHashes() { }

    static String hash(String password) {
        byte[] salt = new byte[16];
        RANDOM.nextBytes(salt);
        Base64.Encoder encoder = Base64.getEncoder();
        return "pbkdf2-sha256$" + ITERATIONS + "$" + encoder.encodeToString(salt)
                + "$" + encoder.encodeToString(derive(password, salt, ITERATIONS));
    }

    static boolean matches(String password, String storedHash) {
        String[] parts = (storedHash == null ? DUMMY_HASH : storedHash).split("\\$", -1);
        if (parts.length != 4 || !parts[0].equals("pbkdf2-sha256")) {
            throw new IllegalStateException("密码散列格式无效");
        }
        int iterations = Integer.parseInt(parts[1]);
        Base64.Decoder decoder = Base64.getDecoder();
        byte[] actual = derive(password, decoder.decode(parts[2]), iterations);
        return MessageDigest.isEqual(actual, decoder.decode(parts[3])) && storedHash != null;
    }

    private static byte[] derive(String password, byte[] salt, int iterations) {
        PBEKeySpec parameters = new PBEKeySpec(password.toCharArray(), salt, iterations, KEY_BITS);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(parameters).getEncoded();
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("无法生成密码散列", exception);
        } finally {
            parameters.clearPassword();
        }
    }
}
