package com.sim.chatserver.web.profile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ContactLifecyclePolicyTest {
    private static final Instant SUBMITTED = Instant.parse("2026-11-17T12:34:56Z");
    private static final ContactIntakeService.Purpose ASSISTANCE = ContactIntakeService.Purpose.ASSISTANCE;
    private static final ContactIntakeService.Purpose MARKETING = ContactIntakeService.Purpose.MARKETING_FOLLOW_UP;

    private static ContactLifecyclePolicy policy(Instant now) {
        return new ContactLifecyclePolicy(Clock.fixed(now, ZoneOffset.UTC));
    }

    @Test
    void profileUsesTwentyFourCalendarMonthsInUtc() {
        var result = policy(SUBMITTED).profile(SUBMITTED, Set.of(ASSISTANCE), Set.of(), false);
        assertEquals(Instant.parse("2028-11-17T12:34:56Z"), result.expiresAt());
        assertEquals(ContactLifecyclePolicy.Reason.ACTIVE_PURPOSE, result.reason());
        assertFalse(result.eraseProfile());
        assertFalse(result.eraseInteractionMetadata());
        var leapDay = Instant.parse("2024-02-29T23:59:59Z");
        assertEquals(Instant.parse("2026-02-28T23:59:59Z"),
                policy(leapDay).profile(leapDay, Set.of(ASSISTANCE), Set.of(), false).expiresAt());
    }

    @Test
    void exactProfileExpiryStopsEveryPurpose() {
        Instant expiry = Instant.parse("2028-11-17T12:34:56Z");
        assertFalse(policy(expiry.minusNanos(1)).profile(SUBMITTED, Set.of(ASSISTANCE), Set.of(), false).eraseProfile());
        var expired = policy(expiry).profile(SUBMITTED, Set.of(ASSISTANCE, MARKETING), Set.of(), false);
        assertTrue(expired.eraseProfile());
        assertTrue(expired.activePurposes().isEmpty());
        assertEquals(ContactLifecyclePolicy.Reason.EXPIRED, expired.reason());
        assertFalse(expired.eraseInteractionMetadata());
    }

    @Test
    void passageOfTimeDoesNotRenewProfilesButNewVoluntarySubmissionDoes() {
        Instant later = SUBMITTED.plus(Duration.ofDays(90));
        var original = policy(SUBMITTED).profile(SUBMITTED, Set.of(ASSISTANCE), Set.of(), false);
        var revisit = policy(later).profile(SUBMITTED, Set.of(ASSISTANCE), Set.of(), false);
        assertEquals(original.expiresAt(), revisit.expiresAt());
        var resubmitted = policy(later).profile(later, Set.of(ASSISTANCE), Set.of(), false);
        assertTrue(resubmitted.expiresAt().isAfter(original.expiresAt()));
    }

    @Test
    void visitorIdHasAnAbsoluteOneHundredEightyDayLifetime() {
        Instant expiry = SUBMITTED.plus(Duration.ofDays(180));
        var revisit = policy(SUBMITTED.plus(Duration.ofDays(90))).visitorId(SUBMITTED);
        assertEquals(expiry, revisit.expiresAt());
        assertTrue(revisit.retain());
        assertTrue(policy(expiry.minusNanos(1)).visitorId(SUBMITTED).retain());
        assertFalse(policy(expiry).visitorId(SUBMITTED).retain());
        assertFalse(policy(expiry.plusSeconds(1)).visitorId(SUBMITTED).retain());
    }

    @Test
    void eachMetadataObservationExpiresIndependentlyAfterSevenDays() {
        Instant expiry = SUBMITTED.plus(Duration.ofDays(7));
        assertTrue(policy(expiry.minusNanos(1)).metadata(SUBMITTED).retain());
        assertFalse(policy(expiry).metadata(SUBMITTED).retain());
        var newer = policy(expiry).metadata(SUBMITTED.plusSeconds(1));
        assertTrue(newer.retain());
        assertEquals(expiry.plusSeconds(1), newer.expiresAt());
        assertTrue(policy(expiry).visitorId(SUBMITTED).retain());
        assertFalse(policy(expiry).profile(SUBMITTED, Set.of(ASSISTANCE), Set.of(), false).eraseProfile());
    }

    @Test
    void marketingWithdrawalKeepsOnlyTheIndependentAssistancePurpose() {
        var result = policy(SUBMITTED).profile(SUBMITTED, Set.of(ASSISTANCE, MARKETING), Set.of(MARKETING), false);
        assertEquals(Set.of(ASSISTANCE), result.activePurposes());
        assertFalse(result.eraseProfile());
        assertFalse(result.eraseInteractionMetadata());
    }

    @Test
    void assistanceWithdrawalDoesNotInventOrCancelIndependentMarketingPermission() {
        var remaining = policy(SUBMITTED).profile(SUBMITTED, Set.of(ASSISTANCE, MARKETING), Set.of(ASSISTANCE), false);
        assertEquals(Set.of(MARKETING), remaining.activePurposes());
        assertFalse(remaining.eraseProfile());
        var none = policy(SUBMITTED).profile(SUBMITTED, Set.of(ASSISTANCE), Set.of(ASSISTANCE), false);
        assertEquals(ContactLifecyclePolicy.Reason.NO_ACTIVE_PURPOSE, none.reason());
        assertTrue(none.eraseProfile());
        assertTrue(none.activePurposes().isEmpty());
    }

    @Test
    void repeatedWithdrawalIsIdempotentAndCannotReenableAPurpose() {
        var first = policy(SUBMITTED).profile(SUBMITTED, Set.of(ASSISTANCE, MARKETING), Set.of(MARKETING), false);
        var repeated = policy(SUBMITTED).profile(SUBMITTED, first.activePurposes(), Set.of(MARKETING), false);
        assertEquals(first, repeated);
        assertTrue(policy(SUBMITTED).profile(SUBMITTED, Set.of(), Set.of(), false).eraseProfile());
    }

    @Test
    void fullErasureOverridesAllActivePurposesAndIncludesFeatureMetadata() {
        var result = policy(SUBMITTED).profile(SUBMITTED, Set.of(ASSISTANCE, MARKETING), Set.of(), true);
        assertEquals(ContactLifecyclePolicy.Reason.ERASURE_REQUESTED, result.reason());
        assertTrue(result.activePurposes().isEmpty());
        assertTrue(result.eraseProfile());
        assertTrue(result.eraseInteractionMetadata());
    }

    @Test
    void inputAndResultPurposeSetsAreIsolated() {
        var approved = new HashSet<>(Set.of(ASSISTANCE, MARKETING));
        var withdrawn = new HashSet<>(Set.of(MARKETING));
        var result = policy(SUBMITTED).profile(SUBMITTED, approved, withdrawn, false);
        approved.clear();
        withdrawn.clear();
        assertEquals(Set.of(ASSISTANCE), result.activePurposes());
        assertThrows(UnsupportedOperationException.class, () -> result.activePurposes().add(MARKETING));
    }

    @Test
    void futureOrMissingTimestampsCannotExtendRetention() {
        var lifecycle = policy(SUBMITTED);
        assertThrows(IllegalArgumentException.class, () -> lifecycle.profile(SUBMITTED.plusSeconds(1), Set.of(ASSISTANCE), Set.of(), false));
        assertThrows(IllegalArgumentException.class, () -> lifecycle.visitorId(SUBMITTED.plusSeconds(1)));
        assertThrows(IllegalArgumentException.class, () -> lifecycle.metadata(SUBMITTED.plusSeconds(1)));
        assertThrows(IllegalArgumentException.class, () -> lifecycle.visitorId(null));
        assertThrows(IllegalArgumentException.class, () -> lifecycle.metadata(null));
        assertThrows(IllegalArgumentException.class, () -> lifecycle.profile(null, Set.of(), Set.of(), false));
    }

    @Test
    void invalidPurposeStateAndTimeOverflowHaveSanitizedFailures() {
        var lifecycle = policy(SUBMITTED);
        assertThrows(IllegalArgumentException.class, () -> lifecycle.profile(SUBMITTED, null, Set.of(), false));
        var invalid = new HashSet<ContactIntakeService.Purpose>();
        invalid.add(null);
        assertThrows(IllegalArgumentException.class, () -> lifecycle.profile(SUBMITTED, invalid, Set.of(), false));
        var end = policy(Instant.MAX);
        assertEquals("Invalid contact lifecycle state", assertThrows(IllegalArgumentException.class,
                () -> end.visitorId(Instant.MAX.minusSeconds(1))).getMessage());
        assertThrows(IllegalArgumentException.class, () -> end.metadata(Instant.MAX.minusSeconds(1)));
        assertThrows(IllegalArgumentException.class, () -> end.profile(Instant.MAX.minusSeconds(1), Set.of(ASSISTANCE), Set.of(), false));
    }
}