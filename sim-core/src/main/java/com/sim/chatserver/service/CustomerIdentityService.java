package com.sim.chatserver.service;

import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.sim.chatserver.model.CustomerIdentity;
import com.sim.chatserver.model.CustomerIdentitySessionLink;
import com.sim.chatserver.model.CustomerIdentityStore;
import com.sim.chatserver.util.SessionLabelStore;
import com.sim.chatserver.util.SessionLabel;
import com.sim.chatserver.service.identity.ScopedIdentityService;

public class CustomerIdentityService {

    private static final String EMPTY = "";
    private static final String MSG_SESSION_ID_REQUIRED = "sessionId is required";
    private static final String CONFIDENCE_LOW = com.sim.chatserver.util.CommonLiteralConstants.VALUE_LOW;
    private static final String CONFIDENCE_HIGH = "high";
    private static final String CONFIDENCE_MEDIUM = "medium";
    private static final String MSG_IDENTITY_ID_RESOLUTION_FAILED = "Unable to resolve identity id for session link";
    private static final String MSG_SCOPED_SERVICE_REQUIRED = "Scoped identity service is not configured; legacy fallback is not permitted";

    private final ScopedIdentityService scopedService;

    public CustomerIdentityService() {
        this.scopedService = null;
    }

    public CustomerIdentityService(ScopedIdentityService scopedService) {
        this.scopedService = Objects.requireNonNull(scopedService);
    }

    public ScopedIdentityService scopedIdentities() {
        if (scopedService == null) {
            throw new IllegalStateException(MSG_SCOPED_SERVICE_REQUIRED);
        }
        return scopedService;
    }


    private final void readObject(java.io.ObjectInputStream in) throws java.io.IOException {
        throw new java.io.NotSerializableException(getClass().getCanonicalName());
    }

    private final void writeObject(java.io.ObjectOutputStream out) throws java.io.IOException {
        throw new java.io.NotSerializableException(getClass().getCanonicalName());
    }

    public CustomerIdentity resolveOrCreateBySessionId(String sessionId) throws SQLException {
        if (sessionId == null || sessionId.isBlank()) {
            throw new IllegalArgumentException(MSG_SESSION_ID_REQUIRED);
        }

        // 1) existing mapping
        CustomerIdentity existing = CustomerIdentityStore.findBySessionId(sessionId);
        if (existing != null) {
            return existing;
        }

        // 2) enrich from session_labels
        Map<String, SessionLabel> labels = SessionLabelStore.mapDisplayNames(List.of(sessionId));
        SessionLabel label = labels.get(sessionId);

        String displayName = label != null ? blankToNull(label.getDisplayName()) : null;
        String email = label != null ? blankToNull(label.getEmail()) : null;

        // 3) identity resolution priority: email > friendlyName > create new
        CustomerIdentity identity = null;
        String confidence = CONFIDENCE_LOW;

        if (email != null) {
            identity = CustomerIdentityStore.findByCanonicalEmail(email);
            confidence = CONFIDENCE_HIGH;
        }

        if (identity == null && displayName != null) {
            identity = CustomerIdentityStore.findByCanonicalName(displayName);
            confidence = email != null ? CONFIDENCE_HIGH : CONFIDENCE_MEDIUM;
        }

        long identityId = -1L;
        if (identity == null) {
            long newIdentityId = CustomerIdentityStore.insertIdentity(email, displayName, confidence);
            identityId = newIdentityId;
            identity = new CustomerIdentity();
            identity.setIdentityId(Long.valueOf(newIdentityId));
            identity.setCanonicalEmail(email);
            identity.setCanonicalName(displayName);
            identity.setConfidence(confidence);
        } else {
            String identityIdText = Objects.toString(identity.getIdentityId(), EMPTY);
            if (!identityIdText.isBlank()) {
                try {
                    identityId = Long.parseLong(identityIdText);
                } catch (NumberFormatException ex) {
                    throw new SQLException(MSG_IDENTITY_ID_RESOLUTION_FAILED, ex);
                }
            }
        }

        if (identityId <= 0L) {
            throw new SQLException(MSG_IDENTITY_ID_RESOLUTION_FAILED);
        }

        CustomerIdentityStore.upsertSessionLink(identityId, sessionId, displayName, email);
        return identity;
    }

    public List<CustomerIdentitySessionLink> listLinkedSessions(long identityId) throws SQLException {
        return CustomerIdentityStore.listSessionLinks(identityId);
    }

    private String blankToNull(String v) {
        return (v == null || v.isBlank()) ? null : v.trim();
    }
}