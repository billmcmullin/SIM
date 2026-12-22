package com.sim.chatserver.web.admin;

import java.io.IOException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.logging.Level;
import java.util.logging.Logger;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

import java.io.ObjectInputStream;
import java.io.InvalidObjectException;
/**
 * Admin data export backup endpoint.
 */
public class DatabaseBackupServlet extends HttpServlet {
    private static final Logger log = Logger.getLogger(DatabaseBackupServlet.class.getCanonicalName());

    private static final String SESSION_USER = com.sim.chatserver.util.CommonLiteralConstants.VALUE_USER;
    private static final String SESSION_ROLE = com.sim.chatserver.util.CommonLiteralConstants.ROLE;
    private static final DateTimeFormatter BACKUP_TS_FMT = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.US)
            .withZone(ZoneOffset.UTC);

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) {
        if (!isAdmin(req)) {
            sendErrorSafe(resp, HttpServletResponse.SC_UNAUTHORIZED, "Admin authentication required.");
            return;
        }

        String generatedAt = BACKUP_TS_FMT.format(Instant.now());
        String fileName = "chatserver-data-backup-" + generatedAt + ".zip";

        try {
            resp.setStatus(HttpServletResponse.SC_OK);
            resp.setContentType("application/zip");
            resp.setHeader(com.sim.chatserver.util.CommonLiteralConstants.HEADER_CONTENT_DISPOSITION, String.format("attachment; filename=\"%s\"", fileName));
            DatabaseBackupService backupService = new DatabaseBackupService();
            backupService.exportBackup(resp.getOutputStream(), generatedAt);
        } catch (IOException | IllegalStateException e) {
            log.log(Level.SEVERE, "Data backup export failed", e);
            if (!resp.isCommitted()) {
                resp.reset();
                sendErrorSafe(resp, HttpServletResponse.SC_INTERNAL_SERVER_ERROR, "Data export failed.");
            }
        }
    }

    private boolean isAdmin(HttpServletRequest req) {
        if (req == null) {
            return false;
        }
        HttpSession session = req.getSession(false);
        if (session == null || session.getAttribute(SESSION_USER) == null) {
            return false;
        }
        Object roleObj = session.getAttribute(SESSION_ROLE);
        String role = roleObj == null ? "" : String.valueOf(roleObj);
        return com.sim.chatserver.util.CommonLiteralConstants.ROLE_ADMIN.equalsIgnoreCase(role);
    }

    private void sendErrorSafe(HttpServletResponse resp, int status, String message) {
        if (resp == null || resp.isCommitted()) {
            return;
        }
        try {
            resp.sendError(status, message);
        } catch (IOException e) {
            log.log(Level.FINE, "Unable to send backup servlet error response", e);
        }
    }

    private void readObject(ObjectInputStream in) throws IOException, ClassNotFoundException {
        throw new InvalidObjectException(com.sim.chatserver.util.CommonLiteralConstants.MSG_DESERIALIZATION_NOT_ALLOWED);
    }

}
