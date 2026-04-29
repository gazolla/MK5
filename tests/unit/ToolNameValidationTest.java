///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 21+
//DEPS org.junit.jupiter:junit-jupiter:5.10.3
//DEPS org.junit.platform:junit-platform-launcher:1.10.3

import org.junit.jupiter.api.Test;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests the tool name validation regex from ToolRunner.validateToolName().
 * ToolRunner uses: name.matches("[A-Za-z0-9]+")
 * If that regex ever changes, update this test to match.
 */
public class ToolNameValidationTest {

    public static void main(String[] args) {
        var request = LauncherDiscoveryRequestBuilder.request()
                .selectors(DiscoverySelectors.selectClass(ToolNameValidationTest.class))
                .build();
        var listener = new SummaryGeneratingListener();
        LauncherFactory.create().execute(request, listener);
        var summary = listener.getSummary();
        System.out.printf("%nToolNameValidationTest: %d passed, %d failed%n",
                summary.getTestsSucceededCount(), summary.getTestsFailedCount());
        summary.getFailures().forEach(f ->
                System.err.println("  FAIL: " + f.getTestIdentifier().getDisplayName()
                        + " — " + f.getException().getMessage()));
        System.exit(summary.getFailures().isEmpty() ? 0 : 1);
    }

    // Mirrors ToolRunner.validateToolName() — alphanumeric only, no dots, slashes, spaces, etc.
    static boolean isValidToolName(String name) {
        return name.matches("[A-Za-z0-9]+");
    }

    static void assertValidName(String name) {
        if (!isValidToolName(name))
            throw new IllegalArgumentException("Invalid tool name (alphanumeric only): " + name);
    }

    // -------------------------------------------------------------------------
    // Valid names
    // -------------------------------------------------------------------------

    @Test
    void valid_camelCaseName() {
        assertTrue(isValidToolName("WeatherTool"));
    }

    @Test
    void valid_alphanumericName() {
        assertTrue(isValidToolName("Tool123"));
    }

    @Test
    void valid_uppercaseOnly() {
        assertTrue(isValidToolName("ABC"));
    }

    @Test
    void valid_lowercaseOnly() {
        assertTrue(isValidToolName("weather"));
    }

    @Test
    void valid_digitsOnly() {
        assertTrue(isValidToolName("123"));
    }

    // -------------------------------------------------------------------------
    // Invalid names — command injection vectors
    // -------------------------------------------------------------------------

    @Test
    void invalid_subshellInjection() {
        assertFalse(isValidToolName("Tool$(echo hack)"));
    }

    @Test
    void invalid_backtickInjection() {
        assertFalse(isValidToolName("Tool`whoami`"));
    }

    @Test
    void invalid_pipeInjection() {
        assertFalse(isValidToolName("Tool|cat /etc/passwd"));
    }

    @Test
    void invalid_semicolonChaining() {
        assertFalse(isValidToolName("Tool;rm -rf /"));
    }

    @Test
    void invalid_ampersandBackground() {
        assertFalse(isValidToolName("Tool&evil"));
    }

    // -------------------------------------------------------------------------
    // Invalid names — path traversal
    // -------------------------------------------------------------------------

    @Test
    void invalid_relativePathTraversal() {
        assertFalse(isValidToolName("../EvilTool"));
    }

    @Test
    void invalid_absolutePath() {
        assertFalse(isValidToolName("/etc/passwd"));
    }

    @Test
    void invalid_dotInName() {
        // Prevents "Tool.java" becoming "Tool.java.java" or similar tricks
        assertFalse(isValidToolName("Tool.java"));
        assertFalse(isValidToolName("Tool.sh"));
    }

    // -------------------------------------------------------------------------
    // Invalid names — whitespace / empty
    // -------------------------------------------------------------------------

    @Test
    void invalid_spaceInName() {
        assertFalse(isValidToolName("Weather Tool"));
    }

    @Test
    void invalid_emptyString() {
        assertFalse(isValidToolName(""));
    }

    @Test
    void invalid_tabCharacter() {
        assertFalse(isValidToolName("Tool\tName"));
    }

    // -------------------------------------------------------------------------
    // validateToolName throws on invalid input
    // -------------------------------------------------------------------------

    @Test
    void throws_onInvalidName() {
        assertThrows(IllegalArgumentException.class, () -> assertValidName("../Evil"));
        assertThrows(IllegalArgumentException.class, () -> assertValidName("Tool;bad"));
        assertThrows(IllegalArgumentException.class, () -> assertValidName(""));
    }

    @Test
    void doesNotThrow_onValidName() {
        assertDoesNotThrow(() -> assertValidName("WeatherTool"));
        assertDoesNotThrow(() -> assertValidName("Tool42"));
    }
}
