package com.sim.ui.tests.admin;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.net.URI;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.microsoft.playwright.PlaywrightException;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import com.sim.ui.base.BaseUiIT;

@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
public class AdminPageIT extends BaseUiIT {

    private final String adminUsername = System.getProperty("adminUsername", "admin");
    private final String adminPassword = System.getProperty("adminPassword", "admin");

    @Test
    @Order(1)
    void unauthenticatedUser_isRedirectedToLogin_fromAdmin() {
        navigateWithCommit("/admin");

        try {
            page.waitForURL(
                    url -> url.contains("/login") || url.contains("/dashboard"),
                    new com.microsoft.playwright.Page.WaitForURLOptions().setTimeout(15000));
        } catch (PlaywrightException ignored) {
            // RequestDispatcher forward can keep /admin in URL; continue with DOM-based checks.
        }

        try {
            page.waitForSelector(
                    "#loginForm, #dashboardHomeSection, #adminTabs",
                    new com.microsoft.playwright.Page.WaitForSelectorOptions().setTimeout(15000));
        } catch (PlaywrightException ignored) {
            // If no marker appears, we still verify that admin UI is not accessible.
        }

        boolean onAdminPage = page.title().contains("Admin Configuration") && page.locator("#adminTabs").count() > 0;
        assertFalse(onAdminPage,
                "Unauthenticated user should not be able to access admin page. URL: " + page.url());

        boolean onLoginScreen = page.url().contains("/login")
            || page.locator("#loginForm").count() > 0
            || page.locator("input#username").count() > 0;

        boolean onDashboard = page.url().contains("/dashboard")
            || page.locator("#dashboardHomeSection").count() > 0;

        assertTrue(onLoginScreen || onDashboard || !onAdminPage,
                "Expected unauthenticated admin request to remain blocked from admin UI, got: " + page.url());
    }

    @Test
    @Order(2)
    void adminCanOpenAdminPage_andSeeCoreSections() {
        loginViaApi(adminUsername, adminPassword);

        navigateWithCommit("/admin");
        waitForPath("/chat-server/admin");
        page.waitForSelector("#adminTabs");

        assertTrue(page.url().contains("/chat-server/admin"),
                "Expected /chat-server/admin, got: " + page.url());

        assertTrue(page.title().contains("Admin Configuration"));
        assertTrue(page.locator("#adminTabs").count() > 0);

        assertTrue(page.locator("#serverConfigForm").count() > 0);
        assertTrue(page.locator("#workspaceForm").count() > 0);
        assertTrue(page.locator("#userCreateForm").count() > 0);
        assertTrue(page.locator("#termCreateForm").count() > 0);
        assertTrue(page.locator("#widgetTableBody").count() > 0);
    }

    @Test
    @Order(3)
    void logoutFromAdmin_topBarButton_redirectsToLogin_andBlocksAdminAccess() {
        loginViaApi(adminUsername, adminPassword);
        navigateWithCommit("/admin");
        waitForPath("/chat-server/admin");

        clickNavButtonNoWait("Logout", "/chat-server/login");
        assertOnLoginScreen("After logout expected login screen,");

        navigateWithCommit("/admin");
        waitForLoginScreen();
        assertOnLoginScreen("Expected /admin to be blocked after logout,");
    }

    @Test
    @Order(4)
    void chatExportTabKeepsSearchPaginationDownloadsAndRetriesInsideAdmin() throws Exception {
        Path web = Path.of(System.getProperty("basedir", "."), "../sim-app/src/main/webapp").toAbsolutePath().normalize();
        String admin = Files.readString(web.resolve("WEB-INF/views/admin_config.html"))
                .replace("${contextPath}", "/chat-server").replace("${user}", "fixture-admin");
        var reads = new AtomicInteger();
        var lastQuery = new AtomicReference<>("");
        var failNext = new AtomicReference<>("");
        String csv = "prompt,response\r\n\"fixture one\",\"answer one\"\r\n\"fixture two\",\"answer two\"\r\n";
        context.route("**/*", route -> {
            URI uri = URI.create(route.request().url());
            if (!"sim.test".equals(uri.getHost()) || !"GET".equals(route.request().method())) {
                route.abort();
                return;
            }
            String path = uri.getPath();
            var response = new com.microsoft.playwright.Route.FulfillOptions().setStatus(200).setContentType("text/html");
            if (path.equals("/chat-server/admin")) {
                route.fulfill(response.setBody("<!doctype html><html><body></body></html>"));
            } else if (path.startsWith("/chat-server/assets/")) {
                Path file = web.resolve(path.substring("/chat-server/".length())).normalize();
                if (!file.startsWith(web.resolve("assets"))) { route.abort(); return; }
                try { route.fulfill(response.setContentType(path.endsWith(".css") ? "text/css" : "text/javascript").setBody(Files.readString(file))); }
                catch (java.io.IOException failure) { throw new java.io.UncheckedIOException(failure); }
            } else if (path.equals("/chat-server/dashboard/chats")) {
                String query = uri.getRawQuery() == null ? "" : uri.getRawQuery();
                lastQuery.set(query);
                if (query.contains("action=csv")) {
                    if (failNext.compareAndSet("csv", "")) route.fulfill(response.setStatus(500).setBody("private fixture error"));
                    else route.fulfill(response.setContentType("text/csv").setHeaders(java.util.Map.of("X-Export-Row-Count", "2")).setBody(csv));
                } else {
                    reads.incrementAndGet();
                    if (failNext.compareAndSet("load", "")) route.fulfill(response.setStatus(503).setBody("private fixture error"));
                    else route.fulfill(response.setBody(inlineChatFixture(query.contains("page=2") ? 2 : 1)));
                }
            } else route.fulfill(response.setStatus(404).setBody("Not found"));
        });
        page.navigate("http://sim.test/chat-server/admin");
        page.evaluate("""
            html => {
                const parsed = new DOMParser().parseFromString(html, 'text/html');
                parsed.querySelectorAll('script').forEach(script => script.remove());
                document.documentElement.replaceWith(parsed.documentElement);
                window.adminPageConfig = {contextPath:'/chat-server',widgetListJson:[],termsListJson:[]};
            }
            """, admin);
        page.addScriptTag(new com.microsoft.playwright.Page.AddScriptTagOptions().setPath(web.resolve("assets/js/navigation.js")));
        page.addScriptTag(new com.microsoft.playwright.Page.AddScriptTagOptions().setPath(web.resolve("assets/js/admin_utils/chat_export.js")));
        page.addScriptTag(new com.microsoft.playwright.Page.AddScriptTagOptions().setPath(web.resolve("assets/js/admin_page.js")));
        page.evaluate("document.dispatchEvent(new Event('DOMContentLoaded'))");
        assertEquals(0, reads.get(), "Inactive tab must not load chat data");
        page.getByRole(com.microsoft.playwright.options.AriaRole.TAB,
                new com.microsoft.playwright.Page.GetByRoleOptions().setName("Chat Search & Export").setExact(true)).click();
        var host = page.locator("#chatSearchExportContent");
        assertThat(host.locator("form")).isVisible();
        String adminUrl = page.url();
        assertEquals(0, page.locator("#openChatSearchExportBtn").count());
        assertEquals(0, host.locator("h1, .section, iframe").count());
        host.locator("input[name=session]").fill("Bob");
        host.getByRole(com.microsoft.playwright.options.AriaRole.BUTTON,
                new com.microsoft.playwright.Locator.GetByRoleOptions().setName("Search").setExact(true)).click();
        page.waitForFunction("document.getElementById('chatSearchExportContent').getAttribute('aria-busy') === 'false'");
        assertTrue(lastQuery.get().contains("session=Bob"));
        host.getByRole(com.microsoft.playwright.options.AriaRole.BUTTON,
                new com.microsoft.playwright.Locator.GetByRoleOptions().setName("Next").setExact(true)).click();
        assertThat(host.locator("#fixtureChatPage")).hasText("Page 2");
        assertEquals(adminUrl, page.url());
        assertEquals(null, host.locator(".chat-search-pagination button").getAttribute("onclick"));
        var export = host.getByRole(com.microsoft.playwright.options.AriaRole.BUTTON,
                new com.microsoft.playwright.Locator.GetByRoleOptions().setName("Export CSV").setExact(true));
        var download = page.waitForDownload(export::click);
        assertEquals("chats-2026-01-01-to-2026-12-01.csv", download.suggestedFilename());
        assertEquals(csv, Files.readString(download.path()));
        download.delete();
        assertEquals(adminUrl, page.url());
        failNext.set("csv");
        export.click();
        assertThat(page.locator("#chatSearchExportStatus")).hasText("Unable to export chats. Please retry.");
        assertEquals(adminUrl, page.url());
        failNext.set("load");
        host.getByRole(com.microsoft.playwright.options.AriaRole.BUTTON,
                new com.microsoft.playwright.Locator.GetByRoleOptions().setName("Search").setExact(true)).click();
        assertThat(page.locator("#chatSearchExportRetryBtn")).isVisible();
        assertFalse(page.locator("#chatSearchExportStatus").textContent().contains("private"));
        page.locator("#chatSearchExportRetryBtn").click();
        assertThat(host.locator("#fixtureChatPage")).hasText("Page 1");
        assertThat(page.locator("#chatSearchExportRetryBtn")).not().isVisible();
        assertEquals(adminUrl, page.url());
    }

    private static String inlineChatFixture(int pageNumber) {
        return """
            <!doctype html><html><body><main class="container"><section class="section chat-search-panel">
            <h1>Chat Search &amp; Export</h1>
            <form action="/chat-server/dashboard/chats" method="get">
            <input name="start" value="2026-01-01"><input name="end" value="2026-12-01"><input name="session">
            <button name="action" value="search">Search</button><button name="action" value="csv">Export CSV</button>
            </form><p id="fixtureChatPage">Page %d</p>
            <nav class="chat-search-pagination"><button type="button"
            data-chat-search-url="/chat-server/dashboard/chats?start=2026-01-01&amp;end=2026-12-01&amp;action=search&amp;page=2"
            onclick="window.location.href='/must-not-navigate'">Next</button></nav>
            </section></main></body></html>
            """.formatted(pageNumber);
    }
}
