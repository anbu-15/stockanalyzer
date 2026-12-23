package in.livetrade.auth;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class PasscodeAuthService {
    private static final Duration SESSION_TTL = Duration.ofDays(7);
    private static final Duration LOCKOUT_WINDOW = Duration.ofSeconds(60);
    private static final int MAX_FAILED_ATTEMPTS = 5;

    private final byte[] passcodeHash;
    private final boolean authRequired;
    private final SecureRandom random = new SecureRandom();
    private final Map<String, Instant> sessions = new ConcurrentHashMap<>();
    private final Map<String, AttemptWindow> attemptsByIp = new ConcurrentHashMap<>();

    private record AttemptWindow(int count, Instant windowStart) {}

    public PasscodeAuthService(@Value("${app.passcode:}") String passcode) {
        String trimmed = passcode == null ? "" : passcode.trim();
        this.authRequired = !trimmed.isEmpty();
        this.passcodeHash = this.authRequired ? sha256(trimmed) : new byte[0];
    }

    public boolean authRequired() {
        return authRequired;
    }

    public boolean isRateLimited(String clientIp) {
        AttemptWindow w = attemptsByIp.get(clientIp);
        if (w == null) return false;
        if (Instant.now().isAfter(w.windowStart().plus(LOCKOUT_WINDOW))) {
            attemptsByIp.remove(clientIp);
            return false;
        }
        return w.count() >= MAX_FAILED_ATTEMPTS;
    }

    public String login(String candidatePasscode, String clientIp) {
        if (!authRequired) {
            return null;
        }
        if (candidatePasscode == null || !MessageDigest.isEqual(passcodeHash, sha256(candidatePasscode.trim()))) {
            recordFailure(clientIp);
            return null;
        }
        attemptsByIp.remove(clientIp);
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        sessions.put(token, Instant.now().plus(SESSION_TTL));
        pruneExpired();
        return token;
    }

    public boolean isValidToken(String token) {
        if (!authRequired) return true;
        if (token == null || token.isBlank()) return false;
        Instant exp = sessions.get(token);
        if (exp == null) return false;
        if (Instant.now().isAfter(exp)) {
            sessions.remove(token);
            return false;
        }
        return true;
    }

    public void revoke(String token) {
        if (token != null && !token.isBlank()) {
            sessions.remove(token);
        }
    }

    private void recordFailure(String clientIp) {
        Instant now = Instant.now();
        attemptsByIp.compute(clientIp, (ip, prev) -> {
            if (prev == null || now.isAfter(prev.windowStart().plus(LOCKOUT_WINDOW))) {
                return new AttemptWindow(1, now);
            }
            return new AttemptWindow(prev.count() + 1, prev.windowStart());
        });
    }

    private void pruneExpired() {
        Instant now = Instant.now();
        sessions.entrySet().removeIf(e -> now.isAfter(e.getValue()));
    }

    private static byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (Exception ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
