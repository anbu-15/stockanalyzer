package in.livetrade.auth;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PasscodeAuthServiceTest {

    @Test
    void disabledWhenPasscodeBlank() {
        PasscodeAuthService service = new PasscodeAuthService("   ");
        assertFalse(service.authRequired());
        assertTrue(service.isValidToken(null));
        assertNull(service.login("anything", "127.0.0.1"));
    }

    @Test
    void issuesAndValidatesTokensAndRateLimits() {
        PasscodeAuthService service = new PasscodeAuthService("my-secret-pin");
        assertTrue(service.authRequired());
        assertFalse(service.isValidToken(null));
        assertFalse(service.isValidToken("wrong"));

        String token = service.login("my-secret-pin", "10.0.0.1");
        assertNotNull(token);
        assertTrue(service.isValidToken(token));

        service.revoke(token);
        assertFalse(service.isValidToken(token));

        for (int i = 0; i < 5; i++) {
            assertNull(service.login("bad-pin", "10.0.0.2"));
        }
        assertTrue(service.isRateLimited("10.0.0.2"));
    }
}
