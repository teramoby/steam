package io.speedle.steam.agent;

import static org.assertj.core.api.Assertions.assertThat;

import io.speedle.steam.util.ChildEnvironment;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ChildEnvironmentIsolationTest {
    private static final String SYNTHETIC = "synthetic-not-a-secret";

    @TempDir
    Path tmp;

    /** Spawns a dummy worker and reports (keyVisible, otherVisible) as booleans only. */
    private boolean[] spawn(ProcessBuilder pb) throws Exception {
        Assumptions.assumeTrue(Files.isExecutable(Path.of("/bin/sh")));
        Path script = tmp.resolve("worker.sh");
        Files.writeString(script, "#!/bin/sh\n"
                + "[ -n \"${DEEPSEEK_API_KEY+x}\" ] && printf 1 || printf 0\n"
                + "[ \"${STEAM_TEST_OTHER:-}\" = keep ] && printf 1 || printf 0\n");
        pb.command("/bin/sh", script.toString());
        Process p = pb.start();
        p.getOutputStream().close();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(10, TimeUnit.SECONDS)).isTrue();
        return new boolean[] {out.charAt(0) == '1', out.charAt(1) == '1'};
    }

    @Test
    void spawnedWorkerDoesNotSeeIntakeKeyButKeepsOtherEnvironment() throws Exception {
        ProcessBuilder pb = new ProcessBuilder();
        pb.environment().put("DEEPSEEK_API_KEY", SYNTHETIC);
        pb.environment().put("STEAM_TEST_OTHER", "keep");
        assertThat(spawn(pb)).containsExactly(true, true); // control: key reaches child unscrubbed

        pb = new ProcessBuilder();
        pb.environment().put("DEEPSEEK_API_KEY", SYNTHETIC);
        pb.environment().put("STEAM_TEST_OTHER", "keep");
        ChildEnvironment.scrub(pb);
        assertThat(spawn(pb)).containsExactly(false, true);
    }

    @Test
    void cliRunnerEnvironmentPreparationRemovesKey() throws Exception {
        ProcessBuilder pb = new ProcessBuilder();
        pb.environment().put("DEEPSEEK_API_KEY", SYNTHETIC);
        pb.environment().put("STEAM_TEST_OTHER", "keep");
        CliRunner.prepareEnvironment(pb.environment());
        assertThat(pb.environment()).doesNotContainKey("DEEPSEEK_API_KEY");
        assertThat(pb.environment()).containsEntry("STEAM_TEST_OTHER", "keep");
    }
}
