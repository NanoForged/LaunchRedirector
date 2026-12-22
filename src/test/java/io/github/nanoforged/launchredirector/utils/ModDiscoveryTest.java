package io.github.nanoforged.launchredirector.utils;

import io.github.nanoforged.launchredirector.LaunchRedirector;
import io.github.nanoforged.launchredirector.api.ILaunchConfigPlugin;
import io.github.nanoforged.launchredirector.api.LaunchContext;
import io.github.nanoforged.launchredirector.api.model.AgentSpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ModDiscoveryTest {
    private static final String SIMPLE_AGENT = "{\"jar\":\"agent.jar\"}";

    @TempDir
    Path game;

    @Test
    void indexesEnabledModsBeforeFilteringSpiJars() throws IOException {
        Path mods = enable("content", "plugin");
        Path content = mod("content");
        Path plugin = mod("plugin", "library.jar", "spi.jar", "missing.jar");
        Path library = jar(plugin.resolve("library.jar"), null, false);
        Path spi = jar(plugin.resolve("spi.jar"), null, true);
        jar(mod("disabled", "spi.jar").resolve("spi.jar"), null, true);

        var index = ModJarHelper.getEnabledMods(mods);
        assertEquals(Set.of("content", "plugin"), index.keySet());
        assertEquals(content, index.get("content").directory());
        assertTrue(index.get("content").jars().isEmpty());
        assertEquals(List.of(library, spi), index.get("plugin").jars());
        assertThrows(UnsupportedOperationException.class, index::clear);
        assertThrows(UnsupportedOperationException.class, index.get("plugin").jars()::clear);
        assertEquals(List.of(new ModJarHelper.ModSpec("plugin", List.of(spi))), ModJarHelper.getModSpecs(mods));
    }

    @Test
    void ordersAgentsWithoutSpiAndKeepsTheOrderThroughContextCopies() throws IOException {
        enable("a", "m", "z", "existing");
        Path last = agent("a", """
                {"jar":"agent.jar", "after":["m", "absent"]}
                """);
        Path middle = agent("m", SIMPLE_AGENT);
        Path first = agent("z", """
                {"jar":"agent.jar", "args":"k=v # 42", # pass the hash through
                 "before":["m", "m"]}
                """);
        Path existing = agent("existing", "{\"jar\":\"agent.jar\", \"args\":\"declared\"}");
        agent("disabled", SIMPLE_AGENT);

        var inherited = AgentSpec.of(AgentSpec.Type.JAVAAGENT, existing, "manual");
        var initial = context().toMutable().addJavaAgents(inherited).build();
        var mutable = PluginLoader.applyPlugins(initial).toMutable();
        assertEquals(Set.of("a", "m", "z", "existing"), mutable.getEnabledMods().keySet());
        assertThrows(UnsupportedOperationException.class, mutable.getEnabledMods()::clear);
        assertEquals(List.of(existing, first, middle, last),
                mutable.getJavaAgents().stream().map(AgentSpec::path).toList());

        LaunchContext child = mutable.build();
        assertEquals(mutable.getEnabledMods(), child.getEnabledMods());
        List<String> command = LaunchRedirector.buildCommandLine(child);
        assertEquals(List.of("-javaagent:" + existing + "=manual", "-javaagent:" + first + "=k=v # 42",
                "-javaagent:" + middle, "-javaagent:" + last, "Game"), command.subList(1, command.size()));
    }

    @Test
    void keepsTheFirstDirectoryForDuplicateIdsAndIgnoresBrokenMetadata() throws IOException {
        Path mods = enable("same");
        Path first = agent("same", SIMPLE_AGENT);
        Path duplicate = agent("zzz", SIMPLE_AGENT);
        Files.writeString(duplicate.resolveSibling("mod_info.json"), """
                {"id":"same", "name":"Another #1"} # another copy
                """);
        Files.writeString(mod("corrupt").resolve("mod_info.json"), "{\"id\":\"\\uZZZZ\"}");
        assertEquals(List.of(first), agents());
    }

    @Test
    void cyclesAreDeterministicAndPreserveUnrelatedConstraints() throws IOException {
        enable("x", "y", "a");
        Path x = agent("x", "{\"jar\":\"agent.jar\", \"after\":[\"y\"]}");
        Path y = agent("y", "{\"jar\":\"agent.jar\", \"after\":[\"x\"]}");
        Path a = agent("a", "{\"jar\":\"agent.jar\", \"after\":[\"y\"]}");

        List<Path> order = agents();
        assertEquals(Set.of(x, y, a), Set.copyOf(order));
        assertTrue(order.indexOf(y) < order.indexOf(a));
        assertEquals(order, agents());
    }

    @Test
    void skipsOnlyInvalidDeclarationsAndToleratesBrokenEnabledList() throws IOException {
        Path mods = enable("broken", "badJar", "outside", "absolute", "badArgs", "badOrder", "self", "ok");
        agent("broken", "{");
        Path bad = agent("badJar", SIMPLE_AGENT);
        jar(bad, null, false);
        jar(mods.resolve("outside.jar"), "demo.Agent", false);
        agent("outside", "{\"jar\":\"../outside.jar\"}");
        Path absolute = agent("absolute", SIMPLE_AGENT);
        Files.writeString(absolute.resolveSibling("launchredirector.json"),
                "{\"jar\":\"" + absolute.toString().replace('\\', '/') + "\"}");
        agent("badArgs", "{\"jar\":\"agent.jar\", \"args\":123}");
        agent("badOrder", "{\"jar\":\"agent.jar\", \"before\":[null]}");
        Path self = agent("self", SIMPLE_AGENT);
        jar(self, LaunchRedirector.class.getName(), false);
        Path ok = agent("ok", SIMPLE_AGENT);
        assertEquals(List.of(ok), agents());

        Files.writeString(mods.resolve("enabled_mods.json"), "{");
        assertTrue(agents().isEmpty());
    }

    private LaunchContext context() {
        return LaunchContext.builder().workingDirectory(game).javaHome(Path.of(System.getProperty("java.home")))
                .mainClass("Game").build();
    }

    private List<Path> agents() {
        return PluginLoader.applyPlugins(context()).getJavaAgents().stream().map(AgentSpec::path).toList();
    }

    private Path enable(String... ids) throws IOException {
        Path mods = Files.createDirectories(game.resolve("mods"));
        Files.writeString(mods.resolve("enabled_mods.json"), "{\"enabledMods\":[\"" + String.join("\",\"", ids) + "\"]}");
        return mods;
    }

    private Path mod(String id, String... jars) throws IOException {
        Path directory = Files.createDirectories(game.resolve("mods/Mod " + id));
        String files = jars.length == 0 ? "" : ",\"jars\":[\"" + String.join("\",\"", jars) + "\"]";
        Files.writeString(directory.resolve("mod_info.json"), "{\"id\":\"" + id + "\"" + files + "}");
        return directory;
    }

    private Path agent(String id, String declaration) throws IOException {
        Path directory = mod(id);
        Files.writeString(directory.resolve("launchredirector.json"), declaration);
        return jar(directory.resolve("agent.jar"), "demo.Agent", false);
    }

    private Path jar(Path path, String premain, boolean spi) throws IOException {
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().putValue("Manifest-Version", "1.0");
        if (premain != null) {
            manifest.getMainAttributes().putValue("Premain-Class", premain);
        }
        try (var output = new JarOutputStream(Files.newOutputStream(path), manifest)) {
            if (spi) {
                output.putNextEntry(new JarEntry("META-INF/services/" + ILaunchConfigPlugin.class.getName()));
                output.closeEntry();
            }
        }
        return path;
    }
}
