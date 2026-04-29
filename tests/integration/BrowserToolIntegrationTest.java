///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 21+
//DEPS org.junit.jupiter:junit-jupiter:5.10.3
//DEPS org.junit.platform:junit-platform-launcher:1.10.3

import org.junit.jupiter.api.*;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;

import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.*;

/**
 * Integration test for BrowserTool.
 *
 * Most tests use example.com — a stable, minimal, dependency-free public URL.
 * Network tests are skipped automatically when the host is unreachable.
 * Security and error-handling tests run without network.
 *
 * Requires: jbang in PATH, Java 21+
 */
public class BrowserToolIntegrationTest {

    static final Path   TOOLS_DIR  = Path.of("../../tools").toAbsolutePath();
    static final String STABLE_URL = "https://example.com";

    public static void main(String[] args) {
        var request = LauncherDiscoveryRequestBuilder.request()
                .selectors(DiscoverySelectors.selectClass(BrowserToolIntegrationTest.class))
                .build();
        var listener = new SummaryGeneratingListener();
        LauncherFactory.create().execute(request, listener);
        var summary = listener.getSummary();
        System.out.printf("%nBrowserToolIntegrationTest: %d passed, %d failed%n",
                summary.getTestsSucceededCount(), summary.getTestsFailedCount());
        summary.getFailures().forEach(f ->
                System.err.println("  FAIL: " + f.getTestIdentifier().getDisplayName()
                        + " — " + f.getException().getMessage()));
        System.exit(summary.getFailures().isEmpty() ? 0 : 1);
    }

    // ── Helper ────────────────────────────────────────────────────────────────

    record ToolResult(int exitCode, String stdout, String stderr) {}

    /** Invokes BrowserTool via stdin, exactly as ToolRunner does. */
    static ToolResult runViaStdin(String url) throws Exception {
        Process process = new ProcessBuilder("jbang", "BrowserTool.java")
                .directory(TOOLS_DIR.toFile())
                .redirectErrorStream(false)
                .start();

        try (var stdin = process.getOutputStream()) {
            if (url != null && !url.isBlank())
                stdin.write(url.getBytes());
        }

        var stdoutFuture = CompletableFuture.supplyAsync(() -> {
            try { return new String(process.getInputStream().readAllBytes()).trim(); }
            catch (Exception e) { return ""; }
        });
        var stderrFuture = CompletableFuture.supplyAsync(() -> {
            try { return new String(process.getErrorStream().readAllBytes()).trim(); }
            catch (Exception e) { return ""; }
        });

        if (!process.waitFor(30, TimeUnit.SECONDS)) {
            process.destroy();
            throw new RuntimeException("BrowserTool timed out after 30s");
        }

        return new ToolResult(process.exitValue(), stdoutFuture.join(), stderrFuture.join());
    }

    /** Invokes BrowserTool via command-line argument. */
    static ToolResult runViaArgs(String url) throws Exception {
        Process process = new ProcessBuilder("jbang", "BrowserTool.java", url)
                .directory(TOOLS_DIR.toFile())
                .redirectErrorStream(false)
                .start();

        var stdoutFuture = CompletableFuture.supplyAsync(() -> {
            try { return new String(process.getInputStream().readAllBytes()).trim(); }
            catch (Exception e) { return ""; }
        });
        var stderrFuture = CompletableFuture.supplyAsync(() -> {
            try { return new String(process.getErrorStream().readAllBytes()).trim(); }
            catch (Exception e) { return ""; }
        });

        if (!process.waitFor(30, TimeUnit.SECONDS)) {
            process.destroy();
            throw new RuntimeException("BrowserTool timed out");
        }

        return new ToolResult(process.exitValue(), stdoutFuture.join(), stderrFuture.join());
    }

    // ── Tests: security — no network required ─────────────────────────────────

    @Test
    void browserTool_blockedHost_localhost_exitCode1() throws Exception {
        ToolResult result = runViaArgs("http://localhost/secret");
        assertEquals(1, result.exitCode(), "localhost must be blocked");
        assertTrue(result.stderr().contains("blocked") || result.stderr().contains("Error"),
                "stderr should indicate a blocked host, got: " + result.stderr());
    }

    @Test
    void browserTool_blockedHost_loopback_exitCode1() throws Exception {
        ToolResult result = runViaArgs("http://127.0.0.1/");
        assertEquals(1, result.exitCode(), "127.0.0.1 must be blocked");
    }

    @Test
    void browserTool_blockedHost_privateNetwork_exitCode1() throws Exception {
        ToolResult result = runViaArgs("http://192.168.1.1/");
        assertEquals(1, result.exitCode(), "192.168.x.x must be blocked");
    }

    @Test
    void browserTool_blockedHost_awsMetadataEndpoint_exitCode1() throws Exception {
        ToolResult result = runViaArgs("http://169.254.169.254/latest/meta-data/");
        assertEquals(1, result.exitCode(), "AWS metadata endpoint must be blocked");
    }

    @Test
    void browserTool_blankUrl_exitCode1() throws Exception {
        Process p = new ProcessBuilder("jbang", "BrowserTool.java")
                .directory(TOOLS_DIR.toFile())
                .redirectErrorStream(true)
                .start();

        p.getOutputStream().close(); // close stdin with no input
        CompletableFuture.runAsync(() -> {
            try { p.getInputStream().readAllBytes(); } catch (Exception ignored) {}
        });

        assertTrue(p.waitFor(30, TimeUnit.SECONDS));
        assertEquals(1, p.exitValue(), "Blank URL should return exit code 1");
    }

    // ── Tests: network — uses example.com ────────────────────────────────────

    @BeforeEach
    void requireNetwork() {
        try {
            new java.net.Socket("example.com", 443).close();
        } catch (Exception e) {
            assumeTrue(false, "Skipped: example.com unreachable — " + e.getMessage());
        }
    }

    @Test
    @Tag("network")
    void browserTool_viaStdin_returnsContent() throws Exception {
        ToolResult result = runViaStdin(STABLE_URL);
        assertEquals(0, result.exitCode(), "Exit code should be 0, stderr: " + result.stderr());
        assertFalse(result.stdout().isBlank(), "Output must not be blank");
    }

    @Test
    @Tag("network")
    void browserTool_viaArgs_returnsContent() throws Exception {
        ToolResult result = runViaArgs(STABLE_URL);
        assertEquals(0, result.exitCode(), "Exit code should be 0, stderr: " + result.stderr());
        assertFalse(result.stdout().isBlank(), "Output must not be blank");
    }

    @Test
    @Tag("network")
    void browserTool_outputStartsWithUrlHeader() throws Exception {
        ToolResult result = runViaStdin(STABLE_URL);
        assertEquals(0, result.exitCode());
        assertTrue(result.stdout().startsWith("URL:"),
                "Output should start with 'URL:' — got: "
                        + result.stdout().substring(0, Math.min(50, result.stdout().length())));
        assertTrue(result.stdout().contains(STABLE_URL),
                "Output should contain the original URL");
    }

    @Test
    @Tag("network")
    void browserTool_outputContainsTitleHeader() throws Exception {
        ToolResult result = runViaStdin(STABLE_URL);
        assertEquals(0, result.exitCode());
        assertTrue(result.stdout().contains("Title:"),
                "Output should contain 'Title:' — got: "
                        + result.stdout().substring(0, Math.min(200, result.stdout().length())));
    }

    @Test
    @Tag("network")
    void browserTool_outputContainsContentHeader() throws Exception {
        ToolResult result = runViaStdin(STABLE_URL);
        assertEquals(0, result.exitCode());
        assertTrue(result.stdout().contains("Content:"),
                "Output should contain 'Content:' — got: "
                        + result.stdout().substring(0, Math.min(200, result.stdout().length())));
    }

    @Test
    @Tag("network")
    void browserTool_outputContainsNoRawHtmlTags() throws Exception {
        ToolResult result = runViaStdin(STABLE_URL);
        assertEquals(0, result.exitCode());

        // Check the Content section for raw HTML tags
        String content = result.stdout();
        int contentIdx = content.indexOf("Content:");
        if (contentIdx >= 0) content = content.substring(contentIdx);

        assertFalse(content.contains("<html") || content.contains("<body") || content.contains("<div"),
                "Output must not contain raw HTML tags");
    }

    @Test
    @Tag("network")
    void browserTool_outputRespects12000CharLimit() throws Exception {
        ToolResult result = runViaStdin(STABLE_URL);
        assertEquals(0, result.exitCode());
        assertTrue(result.stdout().length() <= 12500,
                "Output must not exceed the 12000-char limit (allowing for headers)");
    }

    @Test
    @Tag("network")
    void browserTool_acceptsUrlWithoutScheme() throws Exception {
        // BrowserTool should prepend "https://" automatically
        ToolResult result = runViaArgs("example.com");
        assertEquals(0, result.exitCode(),
                "BrowserTool should accept a URL without a scheme, stderr: " + result.stderr());
        assertFalse(result.stdout().isBlank(), "Output must not be blank");
    }

    @Test
    @Tag("network")
    void browserTool_titleMatchesKnownPage() throws Exception {
        // example.com has a well-known title: "Example Domain"
        ToolResult result = runViaStdin(STABLE_URL);
        assertEquals(0, result.exitCode());
        assertTrue(result.stdout().contains("Example Domain"),
                "Title for example.com should be 'Example Domain' — got: "
                        + result.stdout().substring(0, Math.min(200, result.stdout().length())));
    }
}
