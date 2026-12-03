package io.speedle.steam.cli;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Runs each Steam invocation in its own JVM with a temporary project, XDG_CONFIG_HOME and user.home.
 * The "kiro" and "codex" agents are overridden through a user-level agents.json that points at
 * fake shell scripts, so no real CLI, credential or network is used.
 */
class TeamPersistenceJvmTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    private record Result(int exit, String output) {}

    @TempDir
    Path tmp;

    private Path xdg;
    private Path home;
    private Path fakeLog;

    @BeforeEach
    void setUp() throws Exception {
        xdg = Files.createDirectories(tmp.resolve("xdg"));
        home = Files.createDirectories(tmp.resolve("home"));
        fakeLog = tmp.resolve("fake.log");
        Path bin = Files.createDirectories(tmp.resolve("bin"));
        Path kiro = script(bin.resolve("kiro-fake"), """
                #!/bin/sh
                prompt=$(/bin/cat)
                if printf '%s' "$prompt" | /usr/bin/grep -q "lead architect"; then
                  printf 'kiro plan %s\\n' "$*" >> "$FAKE_LOG"
                  printf '%s\\n' '{"mode":"EXECUTE","summary":"assign workers","directResponse":null,"tasks":[{"id":"t1","title":"Write marker","description":"Create marker.txt","acceptance":"marker.txt exists","dependsOn":[],"targetFiles":["marker.txt"],"preferredSpecialty":"code","assignedWorker":"codex"},{"id":"t2","title":"Write qa","description":"Create qa.txt","acceptance":"qa.txt exists","dependsOn":[],"targetFiles":["qa.txt"],"preferredSpecialty":"code","assignedWorker":"claude"}]}'
                  exit 0
                fi
                if printf '%s' "$prompt" | /usr/bin/grep -q "code reviewer"; then
                  printf 'kiro review %s\\n' "$*" >> "$FAKE_LOG"
                  printf '%s\\n' '{"decision":"APPROVE","summary":"ok","issues":[]}'
                  exit 0
                fi
                printf 'kiro unexpected %s\\n' "$*" >> "$FAKE_LOG"
                exit 1
                """);
        Path codex = script(bin.resolve("codex-fake"), """
                #!/bin/sh
                prompt=$(/bin/cat)
                if printf '%s' "$prompt" | /usr/bin/grep -q "implementation agent"; then
                  printf 'codex code %s\\n' "$*" >> "$FAKE_LOG"
                  printf 'codex-done %s\\n' "$*" > marker.txt
                  printf '%s\\n' 'implemented'
                  exit 0
                fi
                printf 'codex unexpected %s\\n' "$*" >> "$FAKE_LOG"
                exit 1
                """);
        Path claude = script(bin.resolve("claude-fake"), """
                #!/bin/sh
                prompt=$(/bin/cat)
                if printf '%s' "$prompt" | /usr/bin/grep -q "implementation agent"; then
                  printf 'claude code %s\\n' "$*" >> "$FAKE_LOG"
                  printf 'claude-done %s run%s\\n' "$*" "$(/usr/bin/wc -l < "$FAKE_LOG")" > qa.txt
                  printf '%s\\n' 'implemented'
                  exit 0
                fi
                printf 'claude unexpected %s\\n' "$*" >> "$FAKE_LOG"
                exit 1
                """);
        String strengths = "{\"PLAN\":99,\"CODE\":90,\"REVIEW\":99,\"JUDGE\":90,\"EXPLORE\":90}";
        Path agents = Files.createDirectories(xdg.resolve("steam")).resolve("agents.json");
        Files.writeString(agents, """
                [
                  {"id":"kiro","displayName":"Fake Kiro","vendor":"fake-kiro","executable":"%s",
                   "readOnlyArgs":[],"writeArgs":[],"modelFlag":"--model","specialties":["code"],
                   "strengths":%s,"enabled":true,
                   "effort":{"syntax":"FLAG","flag":"--effort","values":["low","medium","high"]}},
                  {"id":"codex","displayName":"Fake Codex","vendor":"fake-codex","executable":"%s",
                   "readOnlyArgs":[],"writeArgs":[],"modelFlag":"-m","specialties":["code"],
                   "strengths":%s,"enabled":true,
                   "effort":{"syntax":"CODEX_CONFIG"}},
                  {"id":"claude","displayName":"Fake Claude","vendor":"fake-claude","executable":"%s",
                   "readOnlyArgs":[],"writeArgs":[],"modelFlag":"--model","specialties":["code"],
                   "strengths":%s,"enabled":true,
                   "effort":{"syntax":"FLAG","flag":"--effort","values":["low","medium","high"]}}
                ]
                """.formatted(kiro, strengths, codex, strengths, claude, strengths));
    }

    @Test
    void replEditsPersistAndLaterLaunchesDispatchWithPerRoleOptions() throws Exception {
        Path project = repo("project-a");
        assertThat(steam(null, "team", "-C", project.toString(),
                "--set-backups", "codex", "--max-parallel", "2",
                "--coordinator-model", "kiro=coord-model", "--coordinator-effort", "kiro=high",
                "--worker-model", "codex=worker-model", "--worker-effort", "codex=low",
                "--worker-model", "claude=claude-model").exit()).isZero();

        Result repl = steam("/coordinator kiro\n/workers codex,claude\n/quit\n", "repl", "-C", project.toString());
        assertThat(repl.exit()).isZero();
        assertThat(repl.output()).contains("已保存到项目团队配置");

        JsonNode saved = readTeam(project);
        assertThat(saved.path("coordinator").asText()).isEqualTo("kiro");
        assertThat(saved.path("workers")).extracting(JsonNode::asText).containsExactly("codex", "claude");
        assertThat(saved.path("backupCoordinators")).extracting(JsonNode::asText).containsExactly("codex");
        assertThat(saved.path("maxParallelWorkers").asInt()).isEqualTo(2);
        assertThat(saved.path("coordinatorOptions").path("kiro").path("model").asText()).isEqualTo("coord-model");
        assertThat(saved.path("coordinatorOptions").path("kiro").path("effort").asText()).isEqualTo("high");
        assertThat(saved.path("workerOptions").path("codex").path("model").asText()).isEqualTo("worker-model");
        assertThat(saved.path("workerOptions").path("codex").path("effort").asText()).isEqualTo("low");
        assertThat(saved.path("workerOptions").path("claude").path("model").asText()).isEqualTo("claude-model");

        // A fresh REPL JVM starts with the saved team and does not need any setup input.
        Result restored = steam("/team\n/quit\n", "repl", "-C", project.toString());
        assertThat(restored.exit()).isZero();
        assertThat(restored.output()).contains("Coordinator: kiro").contains("Workers: codex");

        Result run = steam(null, "-C", project.toString(), "-a", "kiro,codex,claude", "create the files");
        assertThat(run.exit()).as(run.output()).isZero();
        assertThat(project.resolve("marker.txt")).content().contains("-m worker-model");
        assertThat(project.resolve("qa.txt")).content().contains("--model claude-model");
        List<String> log = Files.readAllLines(fakeLog);
        assertThat(log).anyMatch(l -> l.startsWith("kiro plan") && l.contains("--model coord-model")
                && l.contains("--effort high"));
        assertThat(log).anyMatch(l -> l.startsWith("codex code") && l.contains("-m worker-model")
                && l.contains("model_reasoning_effort=\"low\""));
        assertThat(log).anyMatch(l -> l.startsWith("claude code") && l.contains("--model claude-model"));
        assertThat(log).noneMatch(l -> l.startsWith("codex") && l.contains("coord-model"));
        assertThat(log).noneMatch(l -> l.startsWith("kiro") && l.contains("worker-model"));

        // Edit one saved worker model; the roster stays and a new process dispatches with the new value.
        assertThat(steam(null, "team", "-C", project.toString(), "--worker-model", "codex=edited-model").exit())
                .isZero();
        JsonNode edited = readTeam(project);
        assertThat(edited.path("workers")).extracting(JsonNode::asText).containsExactly("codex", "claude");
        assertThat(edited.path("workerOptions").path("codex").path("effort").asText()).isEqualTo("low");
        Result rerun = steam(null, "-C", project.toString(), "-a", "kiro,codex,claude", "update the files");
        assertThat(rerun.exit()).as(rerun.output()).isZero();
        assertThat(project.resolve("marker.txt")).content().contains("-m edited-model").doesNotContain("worker-model");
        assertThat(project.resolve("qa.txt")).content().contains("--model claude-model");
        assertThat(Files.readAllLines(fakeLog)).noneMatch(l -> l.startsWith("kiro") && l.contains("edited-model"));

        // Another project is isolated from project A.
        Path other = Files.createDirectories(tmp.resolve("project-b"));
        JsonNode otherTeam = JSON.readTree(steam(null, "team", "-C", other.toString(), "--json").output());
        assertThat(otherTeam.path("coordinator").asText()).isEqualTo("auto");
        assertThat(Files.exists(other.resolve(".steam").resolve("team.json"))).isFalse();
    }

    @Test
    void oneShotOverridesAreNotPersistedAndStayInTheSession() throws Exception {
        Path project = Files.createDirectories(tmp.resolve("project-o"));
        steam(null, "team", "-C", project.toString(), "--set-coordinator", "kiro", "--set-workers", "codex");
        steam(null, "team", "-C", project.toString(), "-c", "codex", "-w", "kiro", "--json");
        assertThat(readTeam(project).path("coordinator").asText()).isEqualTo("kiro");
        assertThat(readTeam(project).path("workers")).extracting(JsonNode::asText).containsExactly("codex");

        Result repl = steam("/coordinator codex\n/team\n/quit\n", "repl", "-C", project.toString(),
                "-w", "kiro", "--worker-model", "codex=temp-model");
        assertThat(repl.exit()).isZero();
        assertThat(repl.output()).contains("Workers: kiro");

        JsonNode saved = readTeam(project);
        assertThat(saved.path("coordinator").asText()).isEqualTo("codex");
        assertThat(saved.path("workers")).extracting(JsonNode::asText).containsExactly("codex");
        assertThat(saved.has("workerOptions")).isFalse();
        assertThat(Files.readString(project.resolve(".steam").resolve("team.json"))).doesNotContain("temp-model");
    }

    @Test
    void userDefaultsSeedNewProjectsWithoutCopyingModelMaps() throws Exception {
        assertThat(steam(null, "team", "--global", "--set-coordinator", "kiro", "--set-workers", "codex",
                "--set-backups", "codex", "--max-parallel", "4",
                "--coordinator-model", "kiro=global-model").exit()).isZero();

        Path b = Files.createDirectories(tmp.resolve("project-b"));
        assertThat(steam("/workers kiro\n/quit\n", "repl", "-C", b.toString()).exit()).isZero();
        JsonNode saved = readTeam(b);
        assertThat(saved.path("coordinator").asText()).isEqualTo("kiro");
        assertThat(saved.path("workers")).extracting(JsonNode::asText).containsExactly("kiro");
        assertThat(saved.path("backupCoordinators")).extracting(JsonNode::asText).containsExactly("codex");
        assertThat(saved.path("maxParallelWorkers").asInt()).isEqualTo(4);
        assertThat(saved.has("coordinatorOptions")).isFalse();
        JsonNode effective = JSON.readTree(steam(null, "team", "-C", b.toString(), "--json").output());
        assertThat(effective.path("coordinatorOptions").path("kiro").path("model").asText())
                .isEqualTo("global-model");

        // A worker-only team command in a fresh project keeps the inherited roster.
        Path d = Files.createDirectories(tmp.resolve("project-d"));
        assertThat(steam(null, "team", "-C", d.toString(), "--worker-model", "codex=local").exit()).isZero();
        JsonNode dSaved = readTeam(d);
        assertThat(dSaved.path("coordinator").asText()).isEqualTo("kiro");
        assertThat(dSaved.path("workers")).extracting(JsonNode::asText).containsExactly("codex");
        assertThat(dSaved.path("maxParallelWorkers").asInt()).isEqualTo(4);
        assertThat(dSaved.has("coordinatorOptions")).isFalse();

        // Another project without a file still follows the user defaults, and they are unchanged.
        Path c = Files.createDirectories(tmp.resolve("project-c"));
        JsonNode cTeam = JSON.readTree(steam(null, "team", "-C", c.toString(), "--json").output());
        assertThat(cTeam.path("source").asText()).isEqualTo("global");
        JsonNode global = JSON.readTree(xdg.resolve("steam").resolve("team.json").toFile());
        assertThat(global.path("workers")).extracting(JsonNode::asText).containsExactly("codex");
    }

    @Test
    void replCanSelectRestrictedProfilesWhileProjectAndAutoRoutingCannot() throws Exception {
        Path project = Files.createDirectories(tmp.resolve("profile-project"));
        Path projectConfig = Files.createDirectory(project.resolve(".steam")).resolve("team.json");
        Files.writeString(projectConfig, """
                {"coordinator":"claude-bedrock","workers":["claude-bedrock","claude-unscrubbed","claude-aws"]}
                """);
        Path claude = script(tmp.resolve("bin/claude"), """
                #!/bin/sh
                /bin/cat >/dev/null
                printf '%s\\n' "$ROUTING_LABEL" >> "$FAKE_LOG"
                printf 'ok\\n'
                """);
        Files.writeString(xdg.resolve("steam/agents.json"), """
                [
                  {"id":"routing-safe","executable":"%1$s","enabled":true,
                   "strengths":{"EXPLORE":1000,"CODE":1000},"env":{"ROUTING_LABEL":"safe"}},
                  {"id":"claude-bedrock","executable":"%1$s","enabled":true,
                   "strengths":{"EXPLORE":2000,"CODE":2000},
                   "env":{"ROUTING_LABEL":"bedrock","CLAUDE_CODE_USE_BEDROCK":"1"}},
                  {"id":"claude-unscrubbed","executable":"%1$s","enabled":true,"envScrub":"OFF",
                   "strengths":{"EXPLORE":2000,"CODE":2000},"env":{"ROUTING_LABEL":"scrub-off"}},
                  {"id":"claude-aws","executable":"%1$s","enabled":true,"passEnv":["AWS_*"],
                   "strengths":{"EXPLORE":2000,"CODE":2000},"env":{"ROUTING_LABEL":"pass-env"}}
                ]
                """.formatted(claude));

        Result repl = steam("""
                /ask auto explore
                /direct auto code
                /workers claude-bedrock
                /direct bedrock worker
                /workers auto
                /coordinator claude-bedrock
                /ask bedrock coordinator
                /coordinator auto
                /prefer claude-bedrock
                /ask bedrock preferred
                /prefer auto
                /ask auto again
                /workers claude-unscrubbed
                /direct unscrubbed worker
                /workers claude-aws
                /direct worker with passthrough
                /workers auto
                /direct auto restored
                /quit
                """, "repl", "-C", project.toString());

        assertThat(repl.exit()).as(repl.output()).isZero();
        assertThat(repl.output()).doesNotContain("未知的 CLI id").contains(
                "ignoring project team selection 'claude-bedrock'",
                "ignoring project team selection 'claude-unscrubbed'",
                "ignoring project team selection 'claude-aws'");
        assertThat(Files.readAllLines(fakeLog)).as(repl.output()).containsExactly(
                "safe", "safe", "bedrock", "bedrock", "bedrock", "safe", "scrub-off", "pass-env", "safe");
    }

    @Test
    void invalidInputAndWriteFailuresDoNotReportSuccessOrChangeTheSession() throws Exception {
        Path invalid = Files.createDirectories(tmp.resolve("project-i"));
        Result bad = steam("/coordinator nosuch\n/workers kiro,nosuch\n/coordinator\n/workers\n/quit\n",
                "repl", "-C", invalid.toString());
        assertThat(bad.exit()).isZero();
        assertThat(bad.output()).contains("未知的 CLI id").doesNotContain("已保存");
        assertThat(Files.exists(invalid.resolve(".steam").resolve("team.json"))).isFalse();

        Path blocked = Files.createDirectories(tmp.resolve("project-w"));
        Files.writeString(blocked.resolve(".steam"), "not a directory");
        Result failed = steam("/coordinator kiro\n/coordinator\n/quit\n", "repl", "-C", blocked.toString());
        assertThat(failed.exit()).isZero();
        assertThat(failed.output()).contains("保存项目团队配置失败")
                .doesNotContain("已保存").doesNotContain("Coordinator: kiro");

        assertThat(Files.exists(invalid.resolve(".steam").resolve("team.json"))).isFalse();
    }

    private JsonNode readTeam(Path project) throws Exception {
        return JSON.readTree(project.resolve(".steam").resolve("team.json").toFile());
    }

    @Test
    void teamWorkerLimitNormalizesCustomAgentCaseAndRejectsCaseInsensitiveDuplicates() throws Exception {
        Path project = repo("worker-limits");
        Path agentsFile = xdg.resolve("steam/agents.json");
        com.fasterxml.jackson.databind.node.ArrayNode agents =
                (com.fasterxml.jackson.databind.node.ArrayNode) JSON.readTree(Files.readString(agentsFile));
        agents.addObject()
                .put("id", "MyAgent")
                .put("displayName", "My Agent")
                .put("vendor", "custom")
                .put("executable", "/bin/sh")
                .put("enabled", true);
        Files.writeString(agentsFile, JSON.writeValueAsString(agents));

        Result initial = steam(
                "",
                "team",
                "-C", project.toString(),
                "--worker-limit", "MyAgent=1",
                "--worker-limit", "kiro=2",
                "--json");
        assertThat(initial.exit()).isEqualTo(0);

        Result updated = steam(
                "",
                "team",
                "-C", project.toString(),
                "--worker-limit", "MyAgent=3",
                "--json");
        assertThat(updated.exit()).isEqualTo(0);

        var workerLimits = JSON.readTree(updated.output()).path("workerLimits");
        assertThat(workerLimits.size()).isEqualTo(2);
        assertThat(workerLimits.get("myagent").asInt()).isEqualTo(3);
        assertThat(workerLimits.get("kiro").asInt()).isEqualTo(2);
        assertThat(workerLimits.has("MyAgent")).isFalse();

        Result duplicate = steam(
                "",
                "team",
                "-C", project.toString(),
                "--worker-limit", "MyAgent=4",
                "--worker-limit", "myagent=5");
        assertThat(duplicate.exit()).isNotEqualTo(0);

        var persistedLimits = JSON.readTree(Files.readString(project.resolve(".steam/team.json"))).path("workerLimits");
        assertThat(persistedLimits.size()).isEqualTo(2);
        assertThat(persistedLimits.get("myagent").asInt()).isEqualTo(3);
        assertThat(persistedLimits.get("kiro").asInt()).isEqualTo(2);
        assertThat(persistedLimits.has("MyAgent")).isFalse();
    }

    @Test
    void cooldownsClearAgentResolvesAliasAndRetainsUnrelatedEntries() throws Exception {
        io.speedle.steam.agent.CooldownStore store =
                new io.speedle.steam.agent.CooldownStore(xdg.resolve("steam/cooldowns.json"));
        store.record("kiro", io.speedle.steam.model.FailureKind.RATE_LIMITED, 600L, "429 agent");
        store.recordModel("kiro", "claude-sonnet-4", io.speedle.steam.model.FailureKind.RATE_LIMITED, 600L, "429 model");
        store.record("codex", io.speedle.steam.model.FailureKind.RATE_LIMITED, 600L, "429 codex");

        Result res = steam(null, "cooldowns", "--clear-agent", "kiro-cli", "--json");
        assertThat(res.exit()).isZero();
        var active = JSON.readTree(res.output());
        assertThat(active.isArray()).isTrue();
        assertThat(active.size()).isEqualTo(1);
        assertThat(active.get(0).get("agentId").asText()).isEqualTo("codex");
    }

    private Path repo(String name) throws Exception {
        Path dir = Files.createDirectories(tmp.resolve(name));
        git(dir, "init", "-b", "main");
        git(dir, "config", "user.email", "steam@localhost");
        git(dir, "config", "user.name", "steam");
        git(dir, "config", "commit.gpgsign", "false");
        Path noHooks = Files.createDirectories(dir.resolve("no-hooks"));
        git(dir, "config", "core.hooksPath", noHooks.toAbsolutePath().toString());
        Files.writeString(dir.resolve("README.md"), "init\n");
        Files.writeString(dir.resolve(".git").resolve("info").resolve("exclude"), ".steam/\nno-hooks/\n");
        git(dir, "add", "README.md");
        git(dir, "commit", "-m", "init");
        return dir;
    }

    private static void git(Path dir, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("git"));
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).directory(dir.toFile())
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        assertThat(p.waitFor(30, TimeUnit.SECONDS)).isTrue();
        assertThat(p.exitValue()).as("git %s", List.of(args)).isZero();
    }

    private Result steam(String stdin, String... args) throws Exception {
        String cp = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        List<String> cmd = new ArrayList<>();
        cmd.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        cmd.add("-Duser.home=" + home);
        cmd.add("-Dfile.encoding=UTF-8");
        cmd.add("-cp");
        cmd.add(cp);
        cmd.add("io.speedle.steam.SteamMain");
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.environment().clear();
        pb.environment().put("PATH", tmp.resolve("bin") + ":/usr/bin:/bin");
        pb.environment().put("XDG_CONFIG_HOME", xdg.toString());
        pb.environment().put("HOME", home.toString());
        pb.environment().put("FAKE_LOG", fakeLog.toString());
        Path out = Files.createTempFile(tmp, "steam-out", ".txt");
        pb.redirectErrorStream(true).redirectOutput(out.toFile());
        Process p = pb.start();
        try (OutputStream os = p.getOutputStream()) {
            if (stdin != null) {
                os.write(stdin.getBytes(StandardCharsets.UTF_8));
            }
        }
        if (!p.waitFor(180, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            throw new AssertionError("steam timed out: " + List.of(args));
        }
        return new Result(p.exitValue(), Files.readString(out, StandardCharsets.UTF_8));
    }

    private static Path script(Path path, String body) throws Exception {
        Files.writeString(path, body.stripIndent());
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwxr-xr-x"));
        return path;
    }
}
