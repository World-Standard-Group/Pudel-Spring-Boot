/* Pudel - A Moderate Discord Chat Bot
 * Copyright (C) 2026 World Standard Group
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published
 * by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package group.worldstandard.pudel.core.service;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;

import group.worldstandard.pudel.core.entity.DPoPKey;
import group.worldstandard.pudel.core.repository.DPoPKeyRepository;

class DPoPKeyRetentionTest {

    private DPoPKeyRepository repository;
    private DPoPKeyCleanupService cleanup;
    private DPoPKeyManager manager;

    @BeforeEach
    void setUp() {
        repository = Mockito.mock(DPoPKeyRepository.class);
        cleanup = new DPoPKeyCleanupService(repository);
        ReflectionTestUtils.setField(cleanup, "cleanupEnabled", true);
        manager = new DPoPKeyManager(repository, new tools.jackson.databind.ObjectMapper());
    }

    @Test
    void purgeDeletesByExpiryAndNotByActiveFlag() {
        when(repository.deleteExpiredKeys(any())).thenReturn(7);

        cleanup.purgeExpiredKeys();

        ArgumentCaptor<Instant> cutoff = ArgumentCaptor.forClass(Instant.class);
        verify(repository).deleteExpiredKeys(cutoff.capture());
        // The cutoff must be "now"; if the rule had regressed to an inactivity or
        // is_active based sweep, it would instead be now minus some window.
        assertTrue(Math.abs(cutoff.getValue().toEpochMilli() - Instant.now().toEpochMilli()) < 5_000);
    }

    @Test
    void purgeIsSkippedWhenDisabled() {
        ReflectionTestUtils.setField(cleanup, "cleanupEnabled", false);

        cleanup.purgeExpiredKeys();

        verify(repository, never()).deleteExpiredKeys(any());
    }

    @Test
    void purgeFailureDoesNotEscapeScheduler() {
        doThrow(new IllegalStateException("db down"))
                .when(repository).deleteExpiredKeys(any());

        // A throw here would kill the @Scheduled invocation.
        cleanup.purgeExpiredKeys();
    }

    @Test
    void deactivatedKeyIsStillRejectedUntilItExpires() {
        DPoPKey key = new DPoPKey();
        key.setKeyId("k1");
        key.setUserId("u1");
        key.setExpiresAt(Instant.now().plusSeconds(3600));
        key.setIsActive(false);
        when(repository.findByKeyId("k1")).thenReturn(Optional.of(key));

        // Deactivation takes effect immediately, independent of the expiry sweep.
        assertTrue(manager.findActiveSession("k1").isEmpty());
    }

    @Test
    void expiredKeyIsRejectedEvenWhenStillFlaggedActive() {
        DPoPKey key = new DPoPKey();
        key.setKeyId("k2");
        key.setUserId("u1");
        key.setExpiresAt(Instant.now().minusSeconds(1));
        key.setIsActive(true);
        when(repository.findByKeyId("k2")).thenReturn(Optional.of(key));

        assertThrows(IllegalStateException.class, () -> manager.requireActiveSession("k2"));
    }
}