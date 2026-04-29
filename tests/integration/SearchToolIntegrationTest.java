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
 * Integration test for SearchTool.
 *
 * Network tests require BRAVE_API_KEY and are skipped automatically when absent.
 * Error-handling tests (blank query, invalid key) run without a valid key.
 *
 * Requires: jbang in PATH, Java 21+
 */
public class SearchToolIntegrationTest {

    static final Path TOOLS_DIR = Path.of("../../tools").toAbsolutePath();

    public static void main(String[] args) {
        var request = LauncherDiscoveryRequestBuilder.request()
                .selectors(DiscoverySelectors.selectClass(SearchToolIntegrationTest.class))
                .build();
        var listener = new SummaryGeneratingListener();
        LauncherFactory.create().execute(request, listener);
        var summary = listener.getSummary();
        System.out.printf("%nSearchToolIntegrationTest: %d passed, %d failed%n",
                summary.getTestsSucceededCount(), summary.getTestsFailedCount());
        summary.getFailures().forEach(f ->
                System.err.println("  FAIL: " + f.getTestIdentifier().getDisplayName()
                        + " — " + f.getException().getMessage()));
        System.exit(summary.getFailures().isEmpty() ? 0 : 1);
    }

    // ── Helper ────────────────────────────────────────────────────────────────

    record ToolResult(int exitCode, String stdout, String stderr) {}

    /** Invokes SearchTool via stdin, exactly as ToolRunner does. */
    static ToolResult runViaStdin(String query) throws Exception {
        return runViaStdin(query, null);
    }

    static ToolResult runViaStdin(String query, String apiKeyOverride) throws Exception {
        var pb = new ProcessBuilder("jbang", "SearchTool.java")
                .directory(TOOLS_DIR.toFile());

        if (apiKeyOverride != null)
            pb.environment().put("BRAVE_API_KEY", apiKeyOverride);

        pb.redirectErrorStream(false);
        Process process = pb.start();

        try (var stdin = process.getOutputStream()) {
            if (query != null && !query.isBlank())
                stdin.write(query.getBytes());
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
            throw new RuntimeException("SearchTool timed out after 30s");
        }

        return new ToolResult(process.exitValue(), stdoutFuture.join(), stderrFuture.join());
    }

    /** Invokes SearchTool via command-line arguments. */
    static ToolResult runViaArgs(String... queryArgs) throws Exception {
        var cmd = new java.util.ArrayList<String>();
        cmd.add("jbang");
        cmd.add("SearchTool.java");
        for (String a : queryArgs) cmd.add(a);

        Process process = new ProcessBuilder(cmd)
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
            throw new RuntimeException("SearchTool timed out");
        }

        return new ToolResult(process.exitValue(), stdoutFuture.join(), stderrFuture.join());
    }

    // ── Tests: no API key required ────────────────────────────────────────────

    @Test
    void searchTool_blankQuery_exitCode1() throws Exception {
        Process p = new ProcessBuilder("jbang", "SearchTool.java")
                .directory(TOOLS_DIR.toFile())
                .redirectErrorStream(true)
                .start();

        p.getOutputStream().close(); // close stdin with no input
        CompletableFuture.runAsync(() -> {
            try { p.getInputStream().readAllBytes(); } catch (Exception ignored) {}
        });

        assertTrue(p.waitFor(30, TimeUnit.SECONDS));
        assertEquals(1, p.exitValue(), "Blank query should return exit code 1");
    }

    @Test
    void searchTool_invalidApiKey_exitCode1() throws Exception {
        ToolResult result = runViaStdin("java virtual threads", "INVALID_KEY");
        assertEquals(1, result.exitCode(),
                "Invalid API key should return exit code 1, stderr: " + result.stderr());
    }

    @Test
    void searchTool_invalidApiKey_reportsHttpError() throws Exception {
        ToolResult result = runViaStdin("java virtual threads", "INVALID_KEY");
        assertTrue(result.stderr().contains("HTTP") || result.stderr().contains("Error"),
                "stderr should mention an HTTP error, got: " + result.stderr());
    }

    // ── Tests: real API key required ──────────────────────────────────────────

    @BeforeEach
    void requireApiKey() {
        assumeTrue(System.getenv("BRAVE_API_KEY") != null,
                "Skipped: BRAVE_API_KEY not set");
    }

    @Test
    @Tag("network")
    void searchTool_viaStdin_returnsNonEmptyOutput() throws Exception {
        ToolResult result = runViaStdin("Java 21 virtual threads");
        assertEquals(0, result.exitCode(), "Exit code should be 0, stderr: " + result.stderr());
        assertFalse(result.stdout().isBlank(), "Output must not be blank");
    }

    @Test
    @Tag("network")
    void searchTool_viaArgs_returnsNonEmptyOutput() throws Exception {
        ToolResult result = runViaArgs("Java", "21", "virtual", "threads");
        assertEquals(0, result.exitCode(), "Exit code should be 0, stderr: " + result.stderr());
        assertFalse(result.stdout().isBlank(), "Output must not be blank");
    }

    @Test
    @Tag("network")
    void searchTool_outputHasNumberedFormat() throws Exception {
        ToolResult result = runViaStdin("artificial intelligence");
        assertEquals(0, result.exitCode());

        // Expected format: "1. Title\n   URL\n   Description\n\n2. ..."
        assertTrue(result.stdout().contains("1."),
                "Output should start with '1.' — got: "
                        + result.stdout().substring(0, Math.min(100, result.stdout().length())));
    }

    @Test
    @Tag("network")
    void searchTool_outputContainsUrl() throws Exception {
        ToolResult result = runViaStdin("site:wikipedia.org Java programming");
        assertEquals(0, result.exitCode());

        assertTrue(result.stdout().contains("https://") || result.stdout().contains("http://"),
                "Output should contain at least one URL");
    }

    @Test
    @Tag("network")
    void searchTool_returnsUpToFiveResults() throws Exception {
        ToolResult result = runViaStdin("open source software");
        assertEquals(0, result.exitCode());

        long count = result.stdout().lines()
                .filter(l -> l.matches("^\\d+\\..*"))
                .count();

        assertTrue(count >= 1 && count <= 5,
                "Expected 1–5 results, got " + count);
    }

    @Test
    @Tag("network")
    void searchTool_noResultsQuery_doesNotCrash() throws Exception {
        // Highly unlikely to return results, but should not crash
        ToolResult result = runViaStdin("xyzzy42qwerty99zzzfoo");
        assertEquals(0, result.exitCode(),
                "SearchTool should not crash on a query with no results, stderr: " + result.stderr());
    }
}
