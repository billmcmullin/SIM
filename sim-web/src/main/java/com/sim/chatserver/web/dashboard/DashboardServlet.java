package com.sim.chatserver.web.dashboard;

import java.io.IOException;
import java.io.PrintWriter;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

import com.sim.chatserver.model.OtherParasoftEntry;
import com.sim.chatserver.model.SessionStat;
import com.sim.chatserver.model.TermSummary;
import com.sim.chatserver.model.TopTopic;
import com.sim.chatserver.model.WidgetStat;
import com.sim.chatserver.service.dashboard.DashboardTermService;
import com.sim.chatserver.startup.AppDataSourceHolder;
import com.sim.chatserver.term.TermChatSnapshot;
import com.sim.chatserver.term.TermsStore;
import com.sim.chatserver.util.DashboardTemplateRenderer;
import com.sim.chatserver.web.util.ServletPathUtil;
import com.sim.chatserver.web.util.ServletRequestParamUtil;
import com.sim.chatserver.widget.WidgetEntry;

import jakarta.enterprise.inject.spi.CDI;
import jakarta.json.Json;
import jakarta.json.JsonArrayBuilder;
import jakarta.json.JsonObjectBuilder;
import jakarta.servlet.ServletException;
import jakarta.servlet.annotation.WebServlet;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;


import java.io.ObjectInputStream;
import java.io.InvalidObjectException;
@WebServlet(name = "DashboardServlet", urlPatterns = {"/dashboard"})
public class DashboardServlet extends HttpServlet {
    private static final Logger log = Logger.getLogger(DashboardServlet.class.getCanonicalName());
    private static final String LOGIN_DISPATCH_PATH = "/log" + "in";

    private static final String TEMPLATE_PATH = "/WEB-INF/views/dashboard.html";
    private static final String TERM_SNAPSHOT_SESSION_KEY = "termDistributionSnapshots";
    private static final String TERM_INCREASE_SNAPSHOT_SESSION_KEY = "termDistributionIncreaseSnapshots";
    private static final String TERM_YESTERDAY_SNAPSHOT_SESSION_KEY = "termDistributionYesterdaySnapshots";

    private static final int DEFAULT_RANGE_DAYS = 14;
    private static final int DEFAULT_ACTIVE_DAYS = 7;
    private static final int TOP_TOPIC_LIMIT = 3;
    private static final int OTHER_PARASOFT_LATEST_LIMIT = 5;

    private static final DateTimeFormatter DATE_FORMATTER = DateTimeFormatter.ISO_LOCAL_DATE;

    private static final ExecutorService DASHBOARD_EXECUTOR = Executors.newFixedThreadPool(
            Math.max(2, Math.min(8, Runtime.getRuntime().availableProcessors())),
            Executors.defaultThreadFactory()
    );

    private static final DashboardCacheRegistry cacheRegistry = new DashboardCacheRegistry();
    private static final DashboardJdbcDataService jdbcDataService = new DashboardJdbcDataService();
    @Override
    public void destroy() {
        DASHBOARD_EXECUTOR.shutdown();
        try {
            if (!DASHBOARD_EXECUTOR.awaitTermination(3, TimeUnit.SECONDS)) {
                DASHBOARD_EXECUTOR.shutdownNow();
            }
        } catch (InterruptedException e) {
            log.log(Level.FINE, "Dashboard executor shutdown interrupted", e);
            DASHBOARD_EXECUTOR.shutdownNow();
            Thread.currentThread().interrupt();
        }
        super.destroy();
    }

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) {
        try {
        HttpSession session = req.getSession(false);
        if (session == null || session.getAttribute(com.sim.chatserver.util.CommonLiteralConstants.VALUE_USER) == null) {
            forwardSafeToLogin(req, resp);
            return;
        }

        String contextPath = ServletPathUtil.safeContextPathStrict(req.getServletContext().getContextPath());
        String role = session.getAttribute(com.sim.chatserver.util.CommonLiteralConstants.ROLE) == null ? "USER" : session.getAttribute(com.sim.chatserver.util.CommonLiteralConstants.ROLE).toString();
        boolean isAdmin = com.sim.chatserver.util.CommonLiteralConstants.ROLE_ADMIN.equalsIgnoreCase(role);
        String adminButtonStyle = isAdmin ? "" : "display:none;";
        String adminHref = contextPath + "/admin";

        String infoMessageHtml = buildInfoMessageHtml(ServletRequestParamUtil.firstParam(req, "msg", 256, true, true));
        AppDataSourceHolder dsHolder = dataSourceHolder();
        TermsStore termsStore = termsStore();

        List<WidgetEntry> widgets = jdbcDataService.loadWidgets();

        LocalDate rangeEnd = parseLocalDate(ServletRequestParamUtil.firstParam(req, com.sim.chatserver.util.CommonLiteralConstants.FIELD_RANGE_END, 256, true, true))
                .orElse(LocalDate.now(ZoneId.systemDefault()));
        LocalDate rangeStart = parseLocalDate(ServletRequestParamUtil.firstParam(req, com.sim.chatserver.util.CommonLiteralConstants.FIELD_RANGE_START, 256, true, true))
                .orElse(rangeEnd.minusDays(DEFAULT_RANGE_DAYS - 1));
        if (rangeStart.isAfter(rangeEnd)) {
            rangeStart = rangeEnd.minusDays(DEFAULT_RANGE_DAYS - 1);
        }

        final int activeDays = DEFAULT_ACTIVE_DAYS;
        final List<WidgetEntry> widgetsFinal = widgets;
        final LocalDate rangeStartFinal = rangeStart;
        final LocalDate rangeEndFinal = rangeEnd;

        final LocalDate dayToday = LocalDate.now(ZoneId.systemDefault());
        final LocalDate dayYesterday = dayToday.minusDays(1);

        DashboardMetricsService metricsService = DashboardMetricsService.create(dsHolder, termsStore, TOP_TOPIC_LIMIT);
        DashboardTermService termService = dashboardTermService();

        CompletableFuture<List<WidgetStat>> widgetStatsFuture = CompletableFuture.supplyAsync(
                () -> cacheRegistry.getWidgetStats(() -> metricsService.buildWidgetStats(widgetsFinal)),
                DASHBOARD_EXECUTOR
        ).completeOnTimeout(List.of(), 1200, TimeUnit.MILLISECONDS);

        CompletableFuture<ProgressStat> chatProgressionFuture = CompletableFuture.supplyAsync(
                () -> cacheRegistry.getChatProgression(() -> metricsService.buildChatProgression(widgetsFinal)),
                DASHBOARD_EXECUTOR
        ).completeOnTimeout(new ProgressStat(0, 0), 900, TimeUnit.MILLISECONDS);

        CompletableFuture<ProgressStat> newUserProgressionFuture = CompletableFuture.supplyAsync(
                () -> cacheRegistry.getNewUserProgression(() -> metricsService.buildNewUserProgression(widgetsFinal)),
                DASHBOARD_EXECUTOR
        ).completeOnTimeout(new ProgressStat(0, 0), 900, TimeUnit.MILLISECONDS);

        CompletableFuture<List<OtherParasoftEntry>> otherParasoftFuture = CompletableFuture.supplyAsync(
                () -> cacheRegistry.getOtherParasoftLatest(
                        () -> metricsService.buildLatestOtherParasoftEntries(widgetsFinal, OTHER_PARASOFT_LATEST_LIMIT)),
                DASHBOARD_EXECUTOR
        ).completeOnTimeout(List.of(), 800, TimeUnit.MILLISECONDS);

        CompletableFuture<List<TopTopic>> topTopicsFuture = CompletableFuture.supplyAsync(
            () -> cacheRegistry.getTopTopics(() -> metricsService.buildTopTopicsTodayVsYesterday(widgetsFinal)),
            DASHBOARD_EXECUTOR
        ).completeOnTimeout(List.of(), 800, TimeUnit.MILLISECONDS);

        CompletableFuture<TermSummary> todayTermSummaryFuture = CompletableFuture.supplyAsync(
            () -> jdbcDataService.loadTermSummary(termService, termsStore, dsHolder, widgetsFinal, dayToday, dayToday),
                DASHBOARD_EXECUTOR
        ).completeOnTimeout(null, 1800, TimeUnit.MILLISECONDS);

        CompletableFuture<TermSummary> yesterdayTermSummaryFuture = CompletableFuture.supplyAsync(
            () -> jdbcDataService.loadTermSummary(termService, termsStore, dsHolder, widgetsFinal, dayYesterday, dayYesterday),
                DASHBOARD_EXECUTOR
        ).completeOnTimeout(null, 1800, TimeUnit.MILLISECONDS);

        CompletableFuture<TermSummary> allTimeTermSummaryFuture = CompletableFuture.supplyAsync(
            () -> jdbcDataService.loadTermSummary(
                    termService,
                    termsStore,
                    dsHolder,
                    widgetsFinal,
                    LocalDate.of(1970, 1, 1),
                    rangeEndFinal),
                DASHBOARD_EXECUTOR
        ).completeOnTimeout(null, 2500, TimeUnit.MILLISECONDS);

        CompletableFuture<SessionOverview> sessionOverviewFuture = CompletableFuture.supplyAsync(
                () -> {
                String key = new StringBuilder(48)
                    .append(rangeStartFinal)
                    .append('|')
                    .append(rangeEndFinal)
                    .append('|')
                    .append(activeDays)
                    .toString();
                    return cacheRegistry.getSessionOverview(key,
                            () -> jdbcDataService.loadSessionOverview(dsHolder, widgetsFinal, rangeStartFinal, rangeEndFinal, activeDays));
                },
                DASHBOARD_EXECUTOR
                    ).completeOnTimeout(null, 900, TimeUnit.MILLISECONDS);

        CompletableFuture<String> lastFiveDaysTrendFuture = CompletableFuture.supplyAsync(
                        () -> jdbcDataService.buildLastFiveDaysTrendJson(dsHolder, widgetsFinal),
                DASHBOARD_EXECUTOR
        ).completeOnTimeout("{\"labels\":[],\"values\":[],\"days\":5}", 700, TimeUnit.MILLISECONDS);

        List<WidgetStat> widgetStats = safeJoin(widgetStatsFuture, List.of(), "widget stats");
        ProgressStat fallbackChatProgression = safeJoin(chatProgressionFuture, new ProgressStat(0, 0), "chat progression");
        ProgressStat newUserProgression = safeJoin(newUserProgressionFuture, new ProgressStat(0, 0), "new user progression");
        List<OtherParasoftEntry> otherParasoftLatest = safeJoin(otherParasoftFuture, List.of(), "other parasoft latest");
        List<TopTopic> dailyTopTopics = safeJoin(topTopicsFuture, List.of(), "top topics today vs yesterday");
        TermSummary todayTermSummary = safeJoin(todayTermSummaryFuture, null, "today term summary");
        TermSummary yesterdayTermSummary = safeJoin(yesterdayTermSummaryFuture, null, "yesterday term summary");
        TermSummary allTimeTermSummary = safeJoin(allTimeTermSummaryFuture, null, "all-time term summary");
        SessionOverview sessionOverview = safeJoin(sessionOverviewFuture, null, "session overview");
        String lastFiveDaysTrendJson = safeJoin(lastFiveDaysTrendFuture, "{\"labels\":[],\"values\":[],\"days\":5}", "last 5 days trend");

        int totalChats = widgetStats.stream().mapToInt(WidgetStat::getCount).sum();

        ProgressStat chatProgression = fallbackChatProgression;

        int todayChats = Math.max(0, chatProgression.getToday());
        int yesterdayChats = Math.max(0, chatProgression.getYesterday());

        int termsToday = sumTermCounts(todayTermSummary);
        int termsYesterday = sumTermCounts(yesterdayTermSummary);
        ProgressStat termsProgression = new ProgressStat(termsToday, termsYesterday);

        String widgetStatsRows = DashboardRowsRenderer.renderWidgetStatsRows(widgetStats, req.getContextPath());
        String dailyTopTermsRows = DashboardRowsRenderer.renderDailyTopTermsRows(
            dailyTopTopics,
                req.getContextPath()
        );
        String otherParasoftLatestRows = DashboardRowsRenderer.renderOtherParasoftLatestRows(otherParasoftLatest, req.getContextPath());

        String termChartJson = toChartJson(todayTermSummary);
        String termChartTotalJson = toChartJson(allTimeTermSummary);

        if (allTimeTermSummary != null) {
            storeTermSnapshots(session, allTimeTermSummary);
        } else {
            session.removeAttribute(TERM_SNAPSHOT_SESSION_KEY);
        }

        Map<String, Integer> increaseMap = buildTermTotalMap(todayTermSummary);
        String termIncreaseMapJson = buildTermIncreaseMapJson(increaseMap);

        Map<String, Integer> totalMap = buildTermTotalMap(allTimeTermSummary);
        String termTotalMapJson = buildTermTotalMapJson(totalMap);

        Map<String, List<TermChatSnapshot>> increaseOnlySnapshots = copySnapshots(todayTermSummary);
        storeIncreaseSnapshots(session, increaseOnlySnapshots);

        // store strict yesterday-only snapshots for Top 3 Yesterday drilldown
        Map<String, List<TermChatSnapshot>> yesterdayOnlySnapshots = copySnapshots(yesterdayTermSummary);
        storeYesterdaySnapshots(session, yesterdayOnlySnapshots);

        String sessionRows;
        String sessionChartJson = jdbcDataService.buildEmptySessionPayload(rangeStart, rangeEnd);
        int totalUsers = 0;
        int activeUsers = 0;
        int inactiveUsers = 0;

        int newSessionsToday = 0;
        int newSessionsYesterday = 0;
        ProgressStat newSessionsProgression = new ProgressStat(0, 0);

        if (sessionOverview != null) {
            sessionRows = DashboardRowsRenderer.renderSessionRows(
                    sessionOverview.getTopSessions(),
                    jdbcDataService.loadSessionLabels(sessionOverview.getTopSessions()),
                    contextPath);
            sessionChartJson = jdbcDataService.buildSessionChartPayload(sessionOverview, rangeStart, rangeEnd);

            totalUsers = sessionOverview.getTotalUsers();
            activeUsers = sessionOverview.getActiveUsers();
            inactiveUsers = sessionOverview.getInactiveUsers();

            newSessionsToday = sessionOverview.getNewSessionsToday();
            newSessionsYesterday = sessionOverview.getNewSessionsYesterday();
            newSessionsProgression = sessionOverview.getNewSessionsProgression() == null
                    ? new ProgressStat(newSessionsToday, newSessionsYesterday)
                    : sessionOverview.getNewSessionsProgression();
        } else {
            sessionRows = DashboardRowsRenderer.renderSessionRows(List.of(), Map.of(), contextPath);
        }

        String template = DashboardTemplateRenderer.loadTemplateCached(req.getServletContext(), TEMPLATE_PATH);
        String userName = String.valueOf(session.getAttribute(com.sim.chatserver.util.CommonLiteralConstants.VALUE_USER));

        String rendered = DashboardTemplateRenderer.renderTemplate(template, Map.ofEntries(
                Map.entry(com.sim.chatserver.util.CommonLiteralConstants.VALUE_USER, DashboardTemplateRenderer.escapeHtml(userName)),
                Map.entry("contextPath", contextPath),
                Map.entry(com.sim.chatserver.util.CommonLiteralConstants.ROLE, DashboardTemplateRenderer.escapeHtml(role)),
            Map.entry("adminButtonStyle", DashboardTemplateRenderer.escapeHtml(adminButtonStyle)),
            Map.entry("adminHref", DashboardTemplateRenderer.escapeHtml(adminHref)),
                Map.entry("dashboardInfoMessage", infoMessageHtml),
                Map.entry("totalChats", DashboardTemplateRenderer.escapeHtml(String.valueOf(totalChats))),
                Map.entry("todayChats", DashboardTemplateRenderer.escapeHtml(String.valueOf(todayChats))),
                Map.entry("yesterdayChats", DashboardTemplateRenderer.escapeHtml(String.valueOf(yesterdayChats))),
                Map.entry("chatProgression", formatProgressionHtml(chatProgression)),
                Map.entry("chatProgressionDirection", DashboardTemplateRenderer.escapeHtml(chatProgression.getDirection())),
                Map.entry("newUsersToday", DashboardTemplateRenderer.escapeHtml(String.valueOf(newUserProgression.getToday()))),
                Map.entry("newUsersYesterday", DashboardTemplateRenderer.escapeHtml(String.valueOf(newUserProgression.getYesterday()))),
                Map.entry("newUsersProgression", formatProgressionHtml(newUserProgression)),
                Map.entry("newUsersProgressionDirection", DashboardTemplateRenderer.escapeHtml(newUserProgression.getDirection())),
                Map.entry("termsToday", DashboardTemplateRenderer.escapeHtml(String.valueOf(termsToday))),
                Map.entry("termsYesterday", DashboardTemplateRenderer.escapeHtml(String.valueOf(termsYesterday))),
                Map.entry("termsProgression", formatProgressionHtml(termsProgression)),
                Map.entry("termsProgressionDirection", DashboardTemplateRenderer.escapeHtml(termsProgression.getDirection())),
                Map.entry("dailyTopTermsRows", dailyTopTermsRows),
                Map.entry("otherParasoftLatestRows", otherParasoftLatestRows),
                Map.entry("widgetStatsRows", widgetStatsRows),
                Map.entry("widgetPieChartData", escapeForJs(buildWidgetPieChartData(widgetStats))),
                Map.entry("termChartData", escapeForJs(termChartJson)),
                Map.entry("termChartTotalData", escapeForJs(termChartTotalJson)),
                Map.entry("termIncreaseMapJson", escapeForJs(termIncreaseMapJson)),
                Map.entry("termTotalMapJson", escapeForJs(termTotalMapJson)),
                Map.entry("termLegendDefaultMode", "increase"),
                Map.entry("termIncreaseRangeStart", DashboardTemplateRenderer.escapeHtml(dayToday.format(DATE_FORMATTER))),
                Map.entry("termIncreaseRangeEnd", DashboardTemplateRenderer.escapeHtml(dayToday.format(DATE_FORMATTER))),
                Map.entry("termIncreasePrevRangeStart", DashboardTemplateRenderer.escapeHtml(dayToday.format(DATE_FORMATTER))),
                Map.entry("termIncreasePrevRangeEnd", DashboardTemplateRenderer.escapeHtml(dayToday.format(DATE_FORMATTER))),
                Map.entry("sessionRows", sessionRows),
                Map.entry("sessionRangeStart", DashboardTemplateRenderer.escapeHtml(rangeStart.format(DATE_FORMATTER))),
                Map.entry("sessionRangeEnd", DashboardTemplateRenderer.escapeHtml(rangeEnd.format(DATE_FORMATTER))),
                Map.entry("sessionChartData", escapeForJs(sessionChartJson)),
                Map.entry("activeDays", DashboardTemplateRenderer.escapeHtml(String.valueOf(activeDays))),
                Map.entry("totalUsers", DashboardTemplateRenderer.escapeHtml(String.valueOf(totalUsers))),
                Map.entry("activeUsers", DashboardTemplateRenderer.escapeHtml(String.valueOf(activeUsers))),
                Map.entry("inactiveUsers", DashboardTemplateRenderer.escapeHtml(String.valueOf(inactiveUsers))),
                Map.entry("activeUsersUrl", contextPath + "/dashboard/sessions?activity=active&activeDays=" + activeDays),
                Map.entry("sessionNewToday", DashboardTemplateRenderer.escapeHtml(String.valueOf(newSessionsToday))),
                Map.entry("sessionNewYesterday", DashboardTemplateRenderer.escapeHtml(String.valueOf(newSessionsYesterday))),
                Map.entry("sessionNewProgression", formatProgressionHtml(newSessionsProgression)),
                Map.entry("sessionNewProgressionDirection", DashboardTemplateRenderer.escapeHtml(newSessionsProgression.getDirection())),
                Map.entry("lastFiveDaysTrendData", escapeForJs(lastFiveDaysTrendJson))
        ));

        resp.setContentType(com.sim.chatserver.util.CommonLiteralConstants.CONTENT_TYPE_HTML_UTF8);
        try (PrintWriter out = resp.getWriter()) {
            out.print(rendered);
        }
    
        } catch (IOException | IllegalStateException | IllegalArgumentException | SecurityException e) {
            log.log(Level.WARNING, com.sim.chatserver.util.CommonLiteralConstants.LOG_UNHANDLED_EXCEPTION_IN_DO_GET, e);
            sendErrorSafe(resp, HttpServletResponse.SC_INTERNAL_SERVER_ERROR, com.sim.chatserver.util.CommonLiteralConstants.MSG_REQUEST_HANDLING_FAILED);
        }
    }

    private void sendErrorSafe(HttpServletResponse resp, int status, String message) {
        if (resp == null || resp.isCommitted()) {
            return;
        }
        try {
            resp.sendError(status, message);
        } catch (IOException ioe) {
            log.log(Level.FINE, com.sim.chatserver.util.CommonLiteralConstants.MSG_FALLBACK_SEND_ERROR_WITH_PERIOD, ioe);
        }
    }

    private String buildInfoMessageHtml(String msg) {
        String m = msg == null ? "" : msg.trim();
        if ("noIncreaseForTerm".equalsIgnoreCase(m)) {
            return "<div class=\"dashboard-info-banner\" role=\"status\">No increased chats found for that term today.</div>";
        }
        if ("noYesterdayForTerm".equalsIgnoreCase(m)) {
            return "<div class=\"dashboard-info-banner\" role=\"status\">No chats found for that term yesterday.</div>";
        }
        return "";
    }

    private Optional<LocalDate> parseLocalDate(String value) {
        if (value == null || value.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.of(LocalDate.parse(value.trim(), DATE_FORMATTER));
        } catch (DateTimeParseException e) {
            log.log(Level.FINE, "Invalid local-date parameter for dashboard: {0}", sanitizeForLog(value));
            return Optional.empty();
        }
    }

    private AppDataSourceHolder dataSourceHolder() {
        return CDI.current().select(AppDataSourceHolder.class).get();
    }

    private TermsStore termsStore() {
        return CDI.current().select(TermsStore.class).get();
    }

    private DashboardTermService dashboardTermService() {
        return CDI.current().select(DashboardTermService.class).get();
    }

    private String sanitizeForLog(String value) {
        if (value == null) {
            return "";
        }
        String normalized = value.replace('\r', '_').replace('\n', '_');
        return normalized.length() > 120 ? new String(normalized.toCharArray(), 0, 120) : normalized;
    }

    private void storeTermSnapshots(HttpSession session, TermSummary summary) {
        session.setAttribute(TERM_SNAPSHOT_SESSION_KEY, summary.copyTermSnapshots());
    }

    private void storeIncreaseSnapshots(HttpSession session, Map<String, List<TermChatSnapshot>> snapshots) {
        if (snapshots == null || snapshots.isEmpty()) {
            session.removeAttribute(TERM_INCREASE_SNAPSHOT_SESSION_KEY);
            return;
        }

        Map<String, List<TermChatSnapshot>> copy = new LinkedHashMap<>();
        for (Map.Entry<String, List<TermChatSnapshot>> e : snapshots.entrySet()) {
            copy.put(e.getKey(), e.getValue() == null ? List.of() : new ArrayList<>(e.getValue()));
        }
        session.setAttribute(TERM_INCREASE_SNAPSHOT_SESSION_KEY, copy);
    }

    private void storeYesterdaySnapshots(HttpSession session, Map<String, List<TermChatSnapshot>> snapshots) {
        if (snapshots == null || snapshots.isEmpty()) {
            session.removeAttribute(TERM_YESTERDAY_SNAPSHOT_SESSION_KEY);
            return;
        }

        Map<String, List<TermChatSnapshot>> copy = new LinkedHashMap<>();
        for (Map.Entry<String, List<TermChatSnapshot>> e : snapshots.entrySet()) {
            copy.put(e.getKey(), e.getValue() == null ? List.of() : new ArrayList<>(e.getValue()));
        }
        session.setAttribute(TERM_YESTERDAY_SNAPSHOT_SESSION_KEY, copy);
    }

    private Map<String, List<TermChatSnapshot>> copySnapshots(TermSummary summary) {
        Map<String, List<TermChatSnapshot>> out = new LinkedHashMap<>();
        if (summary == null) {
            return out;
        }

        for (Map.Entry<String, List<TermChatSnapshot>> e : summary.getTermSnapshots().entrySet()) {
            String term = e.getKey();
            if (term == null || term.isBlank()) {
                continue;
            }
            List<TermChatSnapshot> snaps = e.getValue() == null ? List.of() : e.getValue();
            out.put(term, new ArrayList<>(snaps));
        }
        return out;
    }

    private String buildWidgetPieChartData(List<WidgetStat> stats) {
        jakarta.json.JsonArrayBuilder arr = jakarta.json.Json.createArrayBuilder();
        if (stats != null) {
            for (WidgetStat stat : stats) {
                arr.add(jakarta.json.Json.createObjectBuilder()
                        .add(com.sim.chatserver.util.CommonLiteralConstants.KEY_WIDGET_ID, stat.getWidgetId() == null ? "" : stat.getWidgetId())
                        .add(com.sim.chatserver.util.CommonLiteralConstants.HTML_TAG_LABEL, stat.getLabel() == null ? "" : stat.getLabel())
                        .add(com.sim.chatserver.util.CommonLiteralConstants.KEY_COUNT, stat.getCount()));
            }
        }
        return arr.build().toString();
    }

    private String toChartJson(TermSummary summary) {
        if (summary == null || summary.getTermCounts().isEmpty()) {
            return "[]";
        }

        JsonArrayBuilder builder = Json.createArrayBuilder();
        for (Map.Entry<String, Integer> entry : summary.getTermCounts().entrySet()) {
            String label = entry.getKey() == null ? "" : entry.getKey();
            Integer boxedCount = entry.getValue();
            int count = normalizeNonNegativeInt(boxedCount);

            builder.add(Json.createObjectBuilder()
                    .add(com.sim.chatserver.util.CommonLiteralConstants.HTML_TAG_LABEL, label)
                    .add(com.sim.chatserver.util.CommonLiteralConstants.KEY_COUNT, count)
                    .add(com.sim.chatserver.util.CommonLiteralConstants.FIELD_TERM, label));
        }
        return builder.build().toString();
    }

    private String formatProgressionHtml(ProgressStat p) {
        if (p == null) {
            return "0 (0.0%) vs yesterday";
        }

        int delta = p.getDelta();
        long roundedTenthPct = Math.round(p.getPctDelta() * 10.0d);
        boolean negative = roundedTenthPct < 0;
        long abs = Math.abs(roundedTenthPct);
        long whole = abs / 10L;
        long tenths = abs % 10L;

        StringBuilder textBuilder = new StringBuilder();
        if (delta >= 0) {
            textBuilder.append('+');
        }
        textBuilder.append(delta)
                .append(" (");
        if (negative) {
            textBuilder.append('-');
        }
        textBuilder.append(whole)
                .append('.')
                .append(tenths)
                .append("%) vs yesterday");

        String text = textBuilder.toString();
        return DashboardTemplateRenderer.escapeHtml(text);
    }

    private Map<String, Integer> buildTermTotalMap(TermSummary summary) {
        Map<String, Integer> out = new LinkedHashMap<>();
        if (summary == null) {
            return out;
        }
        for (Map.Entry<String, Integer> e : summary.getTermCounts().entrySet()) {
            if (e.getKey() == null || e.getKey().isBlank()) {
                continue;
            }
            out.put(e.getKey(), normalizeNonNegativeInteger(e.getValue()));
        }
        return out;
    }

    private int sumTermCounts(TermSummary summary) {
        if (summary == null || summary.getTermCounts().isEmpty()) {
            return 0;
        }
        int total = 0;
        for (Integer count : summary.getTermCounts().values()) {
            total += normalizeNonNegativeInt(count);
        }
        return total;
    }

    private String buildTermIncreaseMapJson(Map<String, Integer> increaseMap) {
        JsonObjectBuilder obj = Json.createObjectBuilder();
        if (increaseMap != null) {
            for (Map.Entry<String, Integer> e : increaseMap.entrySet()) {
                String k = e.getKey();
                Integer safeValue = normalizeNonNegativeInteger(e.getValue());
                if (k != null) {
                    obj.add(k, normalizeNonNegativeInt(safeValue));
                }
            }
        }
        return obj.build().toString();
    }

    private String buildTermTotalMapJson(Map<String, Integer> totalMap) {
        JsonObjectBuilder obj = Json.createObjectBuilder();
        if (totalMap != null) {
            for (Map.Entry<String, Integer> e : totalMap.entrySet()) {
                String k = e.getKey();
                Integer safeValue = normalizeNonNegativeInteger(e.getValue());
                if (k != null) {
                    obj.add(k, normalizeNonNegativeInt(safeValue));
                }
            }
        }
        return obj.build().toString();
    }

    private static Integer normalizeNonNegativeInteger(Object value) {
        return Integer.valueOf(normalizeNonNegativeInt(value));
    }

    private static int normalizeNonNegativeInt(Object value) {
        if (value == null) {
            return 0;
        }
        String text = value.toString().trim();
        if (text.isEmpty()) {
            return 0;
        }
        try {
            int parsed = Integer.parseInt(text);
            return Math.max(0, parsed);
        } catch (NumberFormatException ex) {
            log.log(Level.FINE, "Invalid non-negative integer value", ex);
            return 0;
        }
    }

    private String escapeForJs(String value) {
        if (value == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(value.length() + 16);
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch == '\\') {
                out.append(com.sim.chatserver.util.CommonLiteralConstants.JSON_ESCAPE_BACKSLASH_TO);
            } else if (ch == '\'') {
                out.append(com.sim.chatserver.util.CommonLiteralConstants.ESCAPED_SINGLE_QUOTE);
            } else if (ch == System.lineSeparator().charAt(System.lineSeparator().length() - 1)) {
                out.append(com.sim.chatserver.util.CommonLiteralConstants.JSON_ESCAPE_NEWLINE_TO);
            } else if (ch == System.lineSeparator().charAt(0)) {
                out.append(com.sim.chatserver.util.CommonLiteralConstants.ESCAPED_CARRIAGE_RETURN);
            } else {
                out.append(ch);
            }
        }
        return out.toString();
    }

    private <T> T safeJoin(CompletableFuture<T> future, T fallback, String label) {
        try {
            return future.join();
        } catch (CompletionException ex) {
            Throwable cause = ex.getCause();
            log.log(Level.WARNING, "Failed to compute " + label, cause == null ? ex : cause);
            return fallback;
        } catch (IllegalStateException | IllegalArgumentException | SecurityException | UnsupportedOperationException | NullPointerException ex) {
            log.log(Level.WARNING, "Failed to compute " + label, ex);
            return fallback;
        }
    }

    private void forwardSafeToLogin(HttpServletRequest req, HttpServletResponse resp) {
        if (!isAllowedForwardPath(LOGIN_DISPATCH_PATH)) {
            sendErrorSafe(resp, HttpServletResponse.SC_BAD_REQUEST, com.sim.chatserver.util.CommonLiteralConstants.MSG_INVALID_FORWARD_PATH);
            return;
        }
        try {
            req.getRequestDispatcher(LOGIN_DISPATCH_PATH).forward(req, resp);
        } catch (IOException | ServletException ex) {
            log.log(Level.FINE, com.sim.chatserver.util.CommonLiteralConstants.LOG_UNABLE_TO_FORWARD_LOGIN, ex);
            sendErrorSafe(resp, HttpServletResponse.SC_UNAUTHORIZED, com.sim.chatserver.util.CommonLiteralConstants.MSG_AUTHENTICATION_REQUIRED);
        }
    }

    private boolean isAllowedForwardPath(String path) {
        if (path == null || path.isBlank()) {
            return false;
        }
        String p = path.trim();
        if (p.isEmpty() || p.charAt(0) != '/' || p.contains(com.sim.chatserver.util.CommonLiteralConstants.SCHEME_SEPARATOR)) {
            return false;
        }
        return LOGIN_DISPATCH_PATH.equals(p);
    }

    private void readObject(ObjectInputStream in) throws IOException, ClassNotFoundException {
        throw new InvalidObjectException(com.sim.chatserver.util.CommonLiteralConstants.MSG_DESERIALIZATION_NOT_ALLOWED);
    }

}

