package io.github.nanoforged.launchredirector;

import io.github.nanoforged.launchredirector.api.LaunchContext;
import io.github.nanoforged.launchredirector.api.model.AgentSpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChildAgentTest {
    public static class Probe {
        public static void premain(String args) {
            System.out.println("agent=[" + args + "]");
        }

        public static void main(String[] args) {
            System.out.println("main");
        }
    }

    @Test
    void passesQuotedEmptyAndOmittedArgumentsToPremain(@TempDir Path directory) throws Exception {
        Path jar = directory.resolve("probe agent.jar");
        writeAgent(jar);
        String json = "{\"tag\":\"space value\",\"path\":\"a\\\\b\"}";
        Path javaHome = Path.of(System.getProperty("java.home"));
        var context = LaunchContext.builder().javaHome(javaHome).workingDirectory(directory)
                .javaAgent(AgentSpec.of(AgentSpec.Type.JAVAAGENT, jar, json))
                .javaAgent(AgentSpec.of(AgentSpec.Type.JAVAAGENT, jar, ""))
                .javaAgent(AgentSpec.of(AgentSpec.Type.JAVAAGENT, jar))
                .classpathEntry(jar).mainClass(Probe.class.getName()).build();
        Path output = directory.resolve("output.txt");
        var builder = new ProcessBuilder(LaunchRedirector.buildCommandLine(context))
                .directory(directory.toFile()).redirectOutput(output.toFile()).redirectError(ProcessBuilder.Redirect.INHERIT);
        String previous = System.getProperty("jdk.lang.Process.allowAmbiguousCommands");
        Process child = LaunchRedirector.startChild(builder);
        try {
            assertTrue(child.waitFor(15, TimeUnit.SECONDS));
            assertEquals(0, child.exitValue());
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
            }
        }
        assertEquals(previous, System.getProperty("jdk.lang.Process.allowAmbiguousCommands"));
        assertEquals(List.of("agent=[" + json + "]", "agent=[]", "agent=[null]", "main"), Files.readAllLines(output));
    }

    private static void writeAgent(Path jar) throws IOException {
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().putValue("Manifest-Version", "1.0");
        manifest.getMainAttributes().putValue("Premain-Class", Probe.class.getName());
        String entry = Probe.class.getName().replace('.', '/') + ".class";
        try (var output = new JarOutputStream(Files.newOutputStream(jar), manifest);
             var bytecode = Probe.class.getResourceAsStream("/" + entry)) {
            output.putNextEntry(new JarEntry(entry));
            bytecode.transferTo(output);
        }
    }
}
