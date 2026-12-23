package in.livetrade.auth;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Duration;
import java.util.Map;

@RestController
@RequestMapping("/api/auth")
public class AuthController {
    private final PasscodeAuthService authService;

    public AuthController(PasscodeAuthService authService) {
        this.authService = authService;
    }

    public record LoginRequest(String passcode) {}

    @GetMapping("/status")
    public Map<String, Object> status(HttpServletRequest request) {
        boolean required = authService.authRequired();
        boolean authenticated = !required || authService.isValidToken(PasscodeAuthFilter.extractToken(request));
        return Map.of("authRequired", required, "authenticated", authenticated);
    }

    @PostMapping("/login")
    public ResponseEntity<?> login(
        @RequestBody(required = false) LoginRequest body,
        HttpServletRequest request,
        HttpServletResponse response
    ) {
        if (!authService.authRequired()) {
            return ResponseEntity.ok(Map.of("authRequired", false, "authenticated", true));
        }
        String clientIp = clientIp(request);
        if (authService.isRateLimited(clientIp)) {
            return ResponseEntity.status(429).body(Map.of("error", "Too many failed attempts. Please wait 60 seconds."));
        }
        String passcode = body != null ? body.passcode() : null;
        String token = authService.login(passcode, clientIp);
        if (token == null) {
            return ResponseEntity.status(401).body(Map.of("error", "Incorrect passcode."));
        }

        ResponseCookie cookie = ResponseCookie.from(PasscodeAuthFilter.SESSION_COOKIE, token)
            .httpOnly(true)
            .secure(isHttps(request))
            .sameSite("Lax")
            .path("/")
            .maxAge(Duration.ofDays(7))
            .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
        return ResponseEntity.ok(Map.of("authRequired", true, "authenticated", true, "token", token));
    }

    @PostMapping("/logout")
    public Map<String, Object> logout(HttpServletRequest request, HttpServletResponse response) {
        authService.revoke(PasscodeAuthFilter.extractToken(request));
        ResponseCookie expired = ResponseCookie.from(PasscodeAuthFilter.SESSION_COOKIE, "")
            .httpOnly(true)
            .secure(isHttps(request))
            .sameSite("Lax")
            .path("/")
            .maxAge(0)
            .build();
        response.addHeader(HttpHeaders.SET_COOKIE, expired.toString());
        return Map.of("authRequired", authService.authRequired(), "authenticated", !authService.authRequired());
    }

    private static boolean isHttps(HttpServletRequest request) {
        String proto = request.getHeader("X-Forwarded-Proto");
        return request.isSecure() || "https".equalsIgnoreCase(proto);
    }

    private static String clientIp(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            return forwarded.split(",")[0].trim();
        }
        return request.getRemoteAddr() != null ? request.getRemoteAddr() : "unknown";
    }
}
