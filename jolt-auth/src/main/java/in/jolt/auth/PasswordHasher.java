package in.jolt.auth;

import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/**
 * Password hashing with PBKDF2-HMAC-SHA256 and a random salt. Stored values look like {@code
 * pbkdf2$iterations$salt$hash} (Base64), and verification is constant-time. Virtual-thread callers
 * park while a platform thread does the work, at most one per CPU at a time.
 */
public final class PasswordHasher {

    /** Iteration count used when none is given. */
    public static final int DEFAULT_ITERATIONS = 210_000;

    private static final int MAX_STORED_ITERATIONS = 10_000_000;
    private static final int SALT_BYTES = 16;
    private static final int KEY_BITS = 256;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Semaphore CPUS =
            new Semaphore(Runtime.getRuntime().availableProcessors(), true);

    private PasswordHasher() {}

    public static String hash(String password) {
        return hash(password, DEFAULT_ITERATIONS);
    }

    public static String hash(String password, int iterations) {
        return hash(password == null ? null : password.toCharArray(), iterations);
    }

    public static String hash(char[] password) {
        return hash(password, DEFAULT_ITERATIONS);
    }

    /** Hashes with a fresh salt; the given array is left untouched. */
    public static String hash(char[] password, int iterations) {
        if (password == null) {
            throw new IllegalArgumentException("password must not be null");
        }
        if (iterations <= 0) {
            throw new IllegalArgumentException("iterations must be positive");
        }
        byte[] salt = new byte[SALT_BYTES];
        RANDOM.nextBytes(salt);
        Base64.Encoder b64 = Base64.getEncoder();
        return "pbkdf2$"
                + iterations
                + "$"
                + b64.encodeToString(salt)
                + "$"
                + b64.encodeToString(derive(password, salt, iterations));
    }

    /** Returns false for a wrong password or any malformed stored value; never throws on input. */
    public static boolean verify(String password, String stored) {
        String[] parts = parse(stored);
        if (parts == null || password == null) {
            return false;
        }
        try {
            int iterations = Integer.parseInt(parts[1]);
            byte[] salt = Base64.getDecoder().decode(parts[2]);
            byte[] expected = Base64.getDecoder().decode(parts[3]);
            return iterations > 0
                    && iterations <= MAX_STORED_ITERATIONS
                    && MessageDigest.isEqual(
                            expected, derive(password.toCharArray(), salt, iterations));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    public static boolean needsRehash(String stored) {
        return needsRehash(stored, DEFAULT_ITERATIONS);
    }

    /**
     * True when {@code stored} is malformed, uses fewer than {@code iterations} iterations, or an
     * implausible count above 10 million.
     */
    public static boolean needsRehash(String stored, int iterations) {
        String[] parts = parse(stored);
        if (parts == null) {
            return true;
        }
        try {
            int count = Integer.parseInt(parts[1]);
            return count < iterations || count > MAX_STORED_ITERATIONS;
        } catch (NumberFormatException e) {
            return true;
        }
    }

    private static String[] parse(String stored) {
        if (stored == null) {
            return null;
        }
        String[] parts = stored.split("\\$");
        return parts.length == 4 && parts[0].equals("pbkdf2") ? parts : null;
    }

    private static byte[] derive(char[] password, byte[] salt, int iterations) {
        if (!Thread.currentThread().isVirtual()) {
            return pbkdf2(password, salt, iterations);
        }
        CPUS.acquireUninterruptibly();
        try {
            var task = new FutureTask<>(() -> pbkdf2(password, salt, iterations));
            Thread.ofPlatform().daemon().name("jolt-password").start(task);
            return await(task);
        } finally {
            CPUS.release();
        }
    }

    private static byte[] await(FutureTask<byte[]> task) {
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    return task.get();
                } catch (InterruptedException e) {
                    interrupted = true;
                } catch (ExecutionException e) {
                    if (e.getCause() instanceof RuntimeException re) throw re;
                    if (e.getCause() instanceof Error err) throw err;
                    throw new IllegalStateException(e.getCause());
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static byte[] pbkdf2(char[] password, byte[] salt, int iterations) {
        PBEKeySpec spec = new PBEKeySpec(password, salt, iterations, KEY_BITS);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                    .generateSecret(spec)
                    .getEncoded();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("PBKDF2 unavailable", e);
        } finally {
            spec.clearPassword();
        }
    }
}
