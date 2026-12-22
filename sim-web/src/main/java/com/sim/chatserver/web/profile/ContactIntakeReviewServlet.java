package com.sim.chatserver.web.profile;

import java.io.IOException;
import java.io.InvalidObjectException;
import java.io.ObjectInputStream;
import java.sql.SQLException;
import java.util.Objects;
import java.util.logging.Logger;
import java.nio.charset.StandardCharsets;
import com.sim.chatserver.service.identity.ScopedIdentity;
import com.sim.chatserver.util.CommonLiteralConstants;
import jakarta.servlet.annotation.WebServlet;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

@WebServlet(name = "ContactIntakeReviewServlet", urlPatterns = "/dashboard/widgets/contact-intake-review")
public final class ContactIntakeReviewServlet extends HttpServlet {
    private static final long serialVersionUID = 1L;
    private static final Logger LOG = Logger.getLogger(ContactIntakeReviewServlet.class.getCanonicalName());
    private static final String IO_FAILURE = "Unable to complete contact review response";
    private static final String AUTHORIZED_DRAFT_REDACTED = "ContactIntake.AuthorizedDraft[redacted]";
    public static final String BINDING_ATTRIBUTE = "com.sim.chatserver.contactIntakeReview";

    public record AuthorizedDraft(ScopedIdentity.Access reviewer, ContactIntakeService.Draft draft) {
        public AuthorizedDraft(ScopedIdentity.Access reviewer, ContactIntakeService.Draft draft) {
            this.reviewer = Objects.requireNonNull(reviewer);
            this.draft = Objects.requireNonNull(draft);
        }
        @Override public String toString() { return AUTHORIZED_DRAFT_REDACTED; }
    }

    @FunctionalInterface
    public interface Resolver { AuthorizedDraft resolve(String authenticatedUser) throws SQLException; }

    public record Binding(ContactIntakeService service, Resolver resolver) {
        public Binding(ContactIntakeService service, Resolver resolver) {
            this.service = Objects.requireNonNull(service);
            this.resolver = Objects.requireNonNull(resolver);
        }
    }

    private void readObject(ObjectInputStream input) throws IOException {
        throw new InvalidObjectException("Contact review serialization is disabled");
    }

    @Override protected void service(HttpServletRequest request, HttpServletResponse response) {
        response.setHeader(CommonLiteralConstants.HEADER_CACHE_CONTROL, CommonLiteralConstants.CACHE_CONTROL_NO_STORE);
        response.setHeader(CommonLiteralConstants.HEADER_X_CONTENT_TYPE_OPTIONS, CommonLiteralConstants.VALUE_NOSNIFF);
        response.setHeader(CommonLiteralConstants.HEADER_REFERRER_POLICY, CommonLiteralConstants.REFERRER_POLICY_NO_REFERRER);
        response.setHeader(CommonLiteralConstants.HEADER_CONTENT_SECURITY_POLICY, "default-src 'none'; style-src 'self' 'unsafe-inline'; base-uri 'none'; frame-ancestors 'self'; form-action 'none'");
        if (!CommonLiteralConstants.HTTP_METHOD_GET.equals(request.getMethod())) {
            response.setHeader("Allow", CommonLiteralConstants.HTTP_METHOD_GET);
            sendError(response, 405, null);
            return;
        }
        doGet(request, response);
    }

    @Override protected void doGet(HttpServletRequest request, HttpServletResponse response) {
        Object configured = getServletContext().getAttribute(BINDING_ATTRIBUTE);
        if (!(configured instanceof Binding binding)) {
            sendError(response, 404, null);
            return;
        }
        var session = request.getSession(false);
        Object user = session == null ? null : session.getAttribute(CommonLiteralConstants.VALUE_USER);
        if (!(user instanceof String authenticatedUser) || authenticatedUser.isBlank() || authenticatedUser.length() > 256) {
            sendError(response, 401, null);
            return;
        }
        if (!CommonLiteralConstants.ROLE_ADMIN.equals(session.getAttribute(CommonLiteralConstants.ROLE))) {
            sendError(response, 403, null);
            return;
        }
        if (request.getQueryString() != null || request.getContentLengthLong() > 0
                || request.getHeader("Transfer-Encoding") != null) {
            sendError(response, 400, null);
            return;
        }
        try {
            AuthorizedDraft authorized = binding.resolver().resolve(authenticatedUser);
            if (authorized == null) {
                sendError(response, 404, null);
                return;
            }
            if (!authenticatedUser.equals(authorized.reviewer().actorId())) {
                sendError(response, 403, null);
                return;
            }
            String html = ContactIntakeReviewRenderer.render(request.getContextPath(), binding.service(),
                    authorized.reviewer(), authorized.draft());
            response.setContentType(CommonLiteralConstants.CONTENT_TYPE_HTML_UTF8);
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            response.getWriter().write(html);
        } catch (SecurityException failure) {
            sendError(response, 403, null);
        } catch (IllegalArgumentException failure) {
            sendError(response, 400, null);
        } catch (SQLException | IllegalStateException failure) {
            sendError(response, 503, "Contact review unavailable");
        } catch (IOException failure) {
            ioFailure(response);
        }
    }

    private static void sendError(HttpServletResponse response, int status, String message) {
        if (response.isCommitted()) return;
        try {
            if (message == null) response.sendError(status);
            else response.sendError(status, message);
        } catch (IOException failure) {
            ioFailure(response);
        }
    }

    private static void ioFailure(HttpServletResponse response) {
        LOG.warning(IO_FAILURE);
        if (!response.isCommitted()) response.setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
    }
}