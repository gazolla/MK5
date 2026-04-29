///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 21+

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Runs all MK4 tests (unit + integration) by launching each JBang test script as a subprocess.
 *
 * Usage:
 *   jbang RunAllTests.java              — runs unit + integration tests
 *   jbang RunAllTests.java --unit       — unit tests only
 *   jbang RunAllTests.java --integration — integration tests only
 *
 * Exit code: 0 if all pass, 1 if any fail.
 */
public class RunAllTests {

    record TestScript(String label, String script, String workingDir) {}

    public static void main(String[] args) throws Exception {
        boolean unitOnly        = hasFlag(args, "--unit");
        boolean integrationOnly = hasFlag(args, "--integration");
        boolean runUnit         = !integrationOnly;
        boolean runIntegration  = !unitOnly;

        List<TestScript> tests = new ArrayList<>();

        if (runUnit) {
            tests.add(new TestScript("Unit: EventTest",              "EventTest.java",              "unit"));
            tests.add(new TestScript("Unit: ToolNameValidationTest", "ToolNameValidationTest.java", "unit"));
        }

        if (runIntegration) {
            tests.add(new TestScript("Integration: SearchToolIntegrationTest",
                    "SearchToolIntegrationTest.java", "integration"));
            tests.add(new TestScript("Integration: BrowserToolIntegrationTest",
                    "BrowserToolIntegrationTest.java", "integration"));
            tests.add(new TestScript("Integration: KernelIntegrationTest",
                    "KernelIntegrationTest.java", "integration"));
            tests.add(new TestScript("Integration: WorkflowIntegrationTest",
                    "WorkflowIntegrationTest.java", "integration"));
        }

        System.out.println("=".repeat(60));
        System.out.println("  MK5 Test Suite");
        System.out.println("=".repeat(60));

        int passed = 0, failed = 0;
        long suiteStart = System.currentTimeMillis();

        for (TestScript test : tests) {
            System.out.printf("%n▶  %s%n", test.label());
            System.out.println("-".repeat(50));

            long start = System.currentTimeMillis();
            int exitCode = runTest(test);
            long elapsed = System.currentTimeMillis() - start;

            if (exitCode == 0) {
                System.out.printf("✔  PASSED  (%.1fs)%n", elapsed / 1000.0);
                passed++;
            } else {
                System.out.printf("✘  FAILED  (%.1fs) — exit code %d%n", elapsed / 1000.0, exitCode);
                failed++;
            }
        }

        long totalElapsed = System.currentTimeMillis() - suiteStart;
        System.out.println();
        System.out.println("=".repeat(60));
        System.out.printf("  Results: %d passed, %d failed  (%.1fs total)%n",
                passed, failed, totalElapsed / 1000.0);
        System.out.println("=".repeat(60));

        System.exit(failed > 0 ? 1 : 0);
    }

    static int runTest(TestScript test) throws Exception {
        // Each test script runs with its own directory as CWD
        // so that relative //SOURCES paths resolve correctly
        File cwd = Path.of(test.workingDir()).toAbsolutePath().toFile();

        Process p = new ProcessBuilder("jbang", test.script())
                .directory(cwd)
                .inheritIO()
                .start();

        // 3-minute timeout per test suite (integration tests can be slow due to jbang compile + network)
        boolean finished = p.waitFor(3, java.util.concurrent.TimeUnit.MINUTES);
        if (!finished) {
            p.destroyForcibly();
            System.err.println("  TIMEOUT: " + test.label() + " exceeded 3 minutes");
            return 2;
        }

        return p.exitValue();
    }

    static boolean hasFlag(String[] args, String flag) {
        for (String a : args) if (flag.equals(a)) return true;
        return false;
    }
}
