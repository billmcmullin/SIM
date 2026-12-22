package com.sim.chatserver.web.profile;

import java.io.IOException;
import java.io.InvalidObjectException;
import java.io.ObjectInputStream;
import java.sql.SQLException;
import java.util.logging.Logger;
import jakarta.servlet.annotation.WebServlet;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

@WebServlet(name = "SyntheticContactDemoServlet", urlPatterns = "/dashboard/widgets/synthetic-contact")
public final class SyntheticContactDemoServlet extends HttpServlet {
    private static final long serialVersionUID = 1L;
    private static final Logger LOG = Logger.getLogger(SyntheticContactDemoServlet.class.getCanonicalName());

    @Override protected void service(HttpServletRequest request, HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store"); response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader(com.sim.chatserver.util.CommonLiteralConstants.HEADER_REFERRER_POLICY, com.sim.chatserver.util.CommonLiteralConstants.REFERRER_POLICY_NO_REFERRER);
        response.setHeader(com.sim.chatserver.util.CommonLiteralConstants.HEADER_CONTENT_SECURITY_POLICY, "default-src 'none'; script-src 'self'; style-src 'self' 'unsafe-inline'; connect-src 'self'; form-action 'none'; frame-ancestors 'none'; base-uri 'none'");
        Object configured = getServletContext().getAttribute(SyntheticContactDemo.ATTRIBUTE);
        if (!(configured instanceof SyntheticContactDemo demo)) { response.setStatus(404); return; }
        if (!com.sim.chatserver.util.CommonLiteralConstants.HTTP_METHOD_GET.equals(request.getMethod())) { response.setHeader("Allow", com.sim.chatserver.util.CommonLiteralConstants.HTTP_METHOD_GET); response.setStatus(405); return; }
        if (request.getQueryString() != null || request.getContentLengthLong() > 0 || request.getHeader("Transfer-Encoding") != null) { response.setStatus(400); return; }
        if (request.getSession(false) == null) { response.setStatus(401); return; }
        try {
            String html = demo.render(request);
            response.setContentType("text/html;charset=UTF-8"); response.getWriter().write(html);
        } catch (SecurityException failure) { response.setStatus(403); }
        catch (SQLException | RuntimeException failure) { if (!response.isCommitted()) response.setStatus(503); }
        catch (IOException failure) { LOG.warning("Unable to complete synthetic demo response"); if (!response.isCommitted()) response.setStatus(503); }
    }

    private void readObject(ObjectInputStream input) throws IOException { throw new InvalidObjectException("Servlet deserialization disabled"); }
}