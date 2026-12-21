/* Pudel - A Moderate Discord Chat Bot
 * Copyright (C) 2026 World Standard Group
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published
 * by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package group.worldstandard.pudel.core.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.Optional;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import tools.jackson.databind.ObjectMapper;

class SessionCookieServiceTest {

    private final SessionCookieService service = new SessionCookieService(
            new ObjectMapper(),
            "pudel_session",
            "",
            "unit-test-cookie-secret",
            "ignored/private.key",
            604800000L
    );

    @Test
    void encryptsAndDecryptsKeyId() {
        Instant expiry = Instant.now().plusSeconds(3600);
        String cookie = service.encrypt("unit-key-id", expiry);

        assertEquals("unit-key-id", service.decrypt(cookie));
    }

    @Test
    void rejectsTamperedCookieValue() {
        Instant expiry = Instant.now().plusSeconds(3600);
        String cookie = service.encrypt("unit-key-id", expiry);
        StringBuilder tampered = new StringBuilder(cookie);
        int lastDot = tampered.lastIndexOf(".");
        tampered.setCharAt(lastDot - 1, tampered.charAt(lastDot - 1) == 'A' ? 'B' : 'A');

        assertThrows(SessionCookieService.InvalidSessionCookieException.class,
                () -> service.decrypt(tampered.toString()));
    }

    @Test
    void readKeyIdReturnsEmptyOnInvalidOrExpiredCookie() {
        MockHttpServletRequest badRequest = new MockHttpServletRequest();
        badRequest.setCookies(new Cookie("pudel_session", "not-a-valid-cookie"));
        assertEquals(Optional.empty(), service.readKeyId(badRequest));

        String expired = service.encrypt("expired-key", Instant.now().minusSeconds(60));
        MockHttpServletRequest expiredRequest = new MockHttpServletRequest();
        expiredRequest.setCookies(new Cookie("pudel_session", expired));
        assertEquals(Optional.empty(), service.readKeyId(expiredRequest));
    }

    @Test
    void writeCookieOmitsDomainWhenBlankAndSetsLax() {
        MockHttpServletResponse response = new MockHttpServletResponse();
        service.writeCookie(response, "unit-key-id", Instant.now().plusSeconds(3600));

        String header = response.getHeader(HttpHeaders.SET_COOKIE);
        assertTrue(header != null && header.contains("SameSite=Lax"), header);
        assertTrue(header.contains("HttpOnly"), header);
        assertTrue(header.contains("Secure"), header);
        assertFalse(header.contains("Domain="), header);
    }

    @Test
    void writeCookieIncludesDomainWhenConfigured() {
        SessionCookieService scoped = new SessionCookieService(
                new ObjectMapper(),
                "pudel_session",
                "worldstandard.group",
                "unit-test-cookie-secret",
                "ignored/private.key",
                604800000L
        );
        MockHttpServletResponse response = new MockHttpServletResponse();
        scoped.writeCookie(response, "unit-key-id", Instant.now().plusSeconds(3600));

        String header = response.getHeader(HttpHeaders.SET_COOKIE);
        assertTrue(header != null && header.contains("Domain=worldstandard.group"), header);
        assertTrue(header.contains("SameSite=Lax"), header);
    }
}
