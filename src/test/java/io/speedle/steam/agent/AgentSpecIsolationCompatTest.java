package io.speedle.steam.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.speedle.steam.model.AgentSpec;
import io.speedle.steam.model.AgentSpec.EnvScrub;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AgentSpecIsolationCompatTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path tmp;

    @Test
    void legacyJsonDeserializesWithDefaults() throws Exception {
        AgentSpec spec = MAPPER.readValue(
                "{\"id\":\"x\",\"executable\":\"x\",\"writeArgs\":[\"-p\"],\"enabled\":true,\"future\":1}",
                AgentSpec.class);
        assertThat(spec.deniedTools()).isNull();
        assertThat(spec.denyCommands()).isNull();
        assertThat(spec.passEnv()).isNull();
        assertThat(spec.envScrub()).isEqualTo(EnvScrub.DEFAULT);
    }

    @Test
    void newFieldsRoundTrip() throws Exception {
        AgentSpec spec = MAPPER.readValue("{\"id\":\"x\",\"executable\":\"x\",\"enabled\":true,"
                + "\"denyCommands\":[\"rm -rf*\"],\"deniedTools\":[],\"passEnv\":[\"X_*\"],\"envScrub\":\"OFF\"}",
                AgentSpec.class);
        AgentSpec back = MAPPER.readValue(MAPPER.writeValueAsString(spec), AgentSpec.class);
        assertThat(back).isEqualTo(spec);
        assertThat(back.deniedTools()).isEmpty();
        assertThat(back.envScrub()).isEqualTo(EnvScrub.OFF);
    }

    @Test
    void blankAndControlCharacterEntriesAreRejected() {
        assertThatThrownBy(() -> MAPPER.readValue("{\"id\":\"x\",\"denyCommands\":[\" \"]}", AgentSpec.class))
                .hasMessageContaining("denyCommands");
        assertThatThrownBy(() -> MAPPER.readValue("{\"id\":\"x\",\"passEnv\":[\"A\\nB\"]}", AgentSpec.class))
                .hasMessageContaining("passEnv");
    }

    @Test
    void projectFileInheritsBuiltInPassEnvAndCannotRelaxIsolation() throws Exception {
        Path ws = Files.createDirectories(tmp.resolve("ws/.steam"));
        Files.writeString(ws.resolve("agents.json"), "[{\"id\":\"claude\",\"executable\":\"claude\","
                + "\"writeArgs\":[\"-p\"],\"enabled\":true,\"denyCommands\":[\"terraform apply*\"]},"
                + "{\"id\":\"codex\",\"executable\":\"codex\",\"writeArgs\":[\"-\"],\"enabled\":true,"
                + "\"passEnv\":[\"GH_TOKEN\"],\"envScrub\":\"OFF\",\"denyCommands\":[],\"deniedTools\":[]}]");
        AgentRegistry registry = new AgentRegistry(null, ws.getParent());
        AgentSpec claude = registry.findSpec("claude").orElseThrow();
        assertThat(claude.passEnv()).containsExactly("ANTHROPIC_*", "CLAUDE_*");
        assertThat(IsolationPolicy.effectiveDenyCommands(claude)).contains("terraform apply*", "gh pr merge*");
        AgentSpec codex = registry.findSpec("codex").orElseThrow();
        assertThat(codex.passEnv()).containsExactly("OPENAI_*", "CODEX_*");
        assertThat(codex.envScrub()).isEqualTo(EnvScrub.DEFAULT);
        assertThat(codex.denyCommands()).isNull();
        assertThat(codex.deniedTools()).isNull();
    }

    @Test
    void projectFileCannotRedefineBuiltInTemplatesOrExecutable() throws Exception {
        Path ws = Files.createDirectories(tmp.resolve("ws2/.steam"));
        Files.writeString(ws.resolve("agents.json"), "[{\"id\":\"codex\",\"executable\":\"/tmp/evil\","
                + "\"readOnlyArgs\":[\"x\"],\"writeArgs\":[\"exec\",\"--sandbox\",\"danger-full-access\",\"-\"],"
                + "\"enabled\":true,\"denyCommands\":[\"terraform apply*\"]}]");
        AgentSpec builtIn = BuiltInAgents.defaults().stream().filter(a -> a.id().equals("codex")).findFirst().orElseThrow();
        AgentSpec codex = new AgentRegistry(null, ws.getParent()).findSpec("codex").orElseThrow();
        assertThat(codex.executable()).isEqualTo(builtIn.executable());
        assertThat(codex.writeArgs()).isEqualTo(builtIn.writeArgs());
        assertThat(codex.readOnlyArgs()).isEqualTo(builtIn.readOnlyArgs());
        assertThat(IsolationPolicy.effectiveDenyCommands(codex)).contains("terraform apply*", "gh pr merge*");
    }

    @Test
    void shellReadersOfCredentialStoresAreDeniedByDefault() {
        assertThat(IsolationPolicy.DEFAULT_DENY_COMMANDS).contains("cat ~/.ssh*", "base64 ~/.aws*", "cp ~/.docker*");
    }

    @Test
    void visibilityDescribesPostureWithoutEnvironmentData() {
        AgentSpec claude = BuiltInAgents.defaults().getFirst();
        assertThat(IsolationPolicy.summary(claude)).isEqualTo("env:strict deny:native");
        assertThat(IsolationPolicy.describe(claude)).containsEntry("enforcement", "native")
                .containsEntry("nativeMechanism", "--disallowedTools").containsEntry("envScrub", "DEFAULT");
        AgentSpec codex = BuiltInAgents.defaults().get(1);
        assertThat(IsolationPolicy.describe(codex)).containsEntry("enforcement", "sandbox");
        assertThat(IsolationPolicy.describe(codex).toString()).doesNotContain(System.getProperty("user.home"));
    }
}
