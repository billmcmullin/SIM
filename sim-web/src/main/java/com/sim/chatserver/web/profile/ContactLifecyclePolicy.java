package com.sim.chatserver.web.profile;

import java.time.Clock;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;

public final class ContactLifecyclePolicy {
    private static final String INVALID = "Invalid contact lifecycle state";
    private static final Duration VISITOR_LIFETIME = Duration.ofDays(180);
    private static final Duration METADATA_LIFETIME = Duration.ofDays(7);

    public enum Reason { ACTIVE_PURPOSE, EXPIRED, NO_ACTIVE_PURPOSE, ERASURE_REQUESTED }

    public record ProfileDecision(Instant expiresAt, Set<ContactIntakeService.Purpose> activePurposes,
            Reason reason, boolean eraseProfile, boolean eraseInteractionMetadata) {
        public ProfileDecision(Instant expiresAt, Set<ContactIntakeService.Purpose> activePurposes, Reason reason,
                boolean eraseProfile, boolean eraseInteractionMetadata) {
            this.expiresAt = Objects.requireNonNull(expiresAt);
            this.activePurposes = Set.copyOf(activePurposes);
            this.reason = Objects.requireNonNull(reason);
            this.eraseProfile = eraseProfile; this.eraseInteractionMetadata = eraseInteractionMetadata;
        }
    }

    public record LifetimeDecision(Instant expiresAt, boolean retain) {
        public LifetimeDecision(Instant expiresAt, boolean retain) {
            this.expiresAt = Objects.requireNonNull(expiresAt); this.retain = retain;
        }
    }

    private final Clock clock;

    public ContactLifecyclePolicy(Clock clock) {
        this.clock = Objects.requireNonNull(clock);
    }

    public ProfileDecision profile(Instant lastVoluntarySubmissionAt,
            Set<ContactIntakeService.Purpose> approvedPurposes,
            Set<ContactIntakeService.Purpose> withdrawnPurposes, boolean fullErasureRequested) {
        Instant now = clock.instant();
        validateTime(lastVoluntarySubmissionAt, now);
        Set<ContactIntakeService.Purpose> active = new HashSet<>(snapshot(approvedPurposes));
        for (ContactIntakeService.Purpose withdrawn : snapshot(withdrawnPurposes)) active.remove(withdrawn);
        Instant expiresAt;
        try {
            expiresAt = lastVoluntarySubmissionAt.atZone(ZoneOffset.UTC).plusMonths(24).toInstant();
        } catch (DateTimeException | ArithmeticException failure) {
            throw new IllegalArgumentException(INVALID);
        }
        Reason reason = fullErasureRequested ? Reason.ERASURE_REQUESTED
                : !now.isBefore(expiresAt) ? Reason.EXPIRED
                : active.isEmpty() ? Reason.NO_ACTIVE_PURPOSE : Reason.ACTIVE_PURPOSE;
        boolean eraseProfile = reason != Reason.ACTIVE_PURPOSE;
        return new ProfileDecision(expiresAt, eraseProfile ? Set.of() : active, reason,
                eraseProfile, fullErasureRequested);
    }

    public LifetimeDecision visitorId(Instant originallyIssuedAt) {
        return lifetime(originallyIssuedAt, VISITOR_LIFETIME);
    }

    public LifetimeDecision metadata(Instant observedAt) {
        return lifetime(observedAt, METADATA_LIFETIME);
    }

    private LifetimeDecision lifetime(Instant startedAt, Duration duration) {
        Instant now = clock.instant();
        validateTime(startedAt, now);
        try {
            Instant expiresAt = startedAt.plus(duration);
            return new LifetimeDecision(expiresAt, now.isBefore(expiresAt));
        } catch (DateTimeException | ArithmeticException failure) {
            throw new IllegalArgumentException(INVALID);
        }
    }

    private static void validateTime(Instant startedAt, Instant now) {
        if (startedAt == null || startedAt.isAfter(now)) throw new IllegalArgumentException(INVALID);
    }

    private static Set<ContactIntakeService.Purpose> snapshot(Set<ContactIntakeService.Purpose> purposes) {
        if (purposes == null || purposes.stream().anyMatch(Objects::isNull)) throw new IllegalArgumentException(INVALID);
        return Set.copyOf(purposes);
    }
}