package io.github.nanoforged.launchredirector.utils;

import io.github.nanoforged.launchredirector.LaunchRedirector;
import io.github.nanoforged.launchredirector.api.model.AgentSpec;
import io.github.nanoforged.launchredirector.api.model.EnabledMod;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.jar.JarFile;

/** Plans child JVM agents without loading their classes into the launcher. */
final class ModAgentLoader {
    private static final String FILE_NAME = "launchredirector.json";

    private record Declaration(AgentSpec agent, Set<String> before, Set<String> after) {}

    private ModAgentLoader() {
    }

    static List<AgentSpec> collect(Map<String, EnabledMod> mods, Set<AgentSpec> inherited) {
        Set<Path> registered = new HashSet<>();
        for (AgentSpec agent : inherited) {
            if (agent.type() == AgentSpec.Type.JAVAAGENT) {
                try {
                    registered.add(agent.path().toRealPath());
                } catch (IOException e) {
                    registered.add(agent.path().toAbsolutePath().normalize());
                }
            }
        }

        Map<String, Declaration> declarations = new HashMap<>();
        mods.forEach((id, mod) -> {
            Path file = mod.directory().resolve(FILE_NAME);
            if (!Files.isRegularFile(file)) {
                return;
            }
            try {
                JSONObject json = ModJarHelper.readJson(file);
                Path relative = Path.of(requireString(json.opt("jar"), "jar"));
                if (relative.getRoot() != null) {
                    throw new IllegalArgumentException("Expected a relative jar path: " + relative);
                }
                Path jar = mod.directory().resolve(relative).normalize();
                Path realJar = validateAgentJar(mod.directory(), jar);
                String args = json.has("args") ? requireString(json.opt("args"), "args") : null;
                AgentSpec agent = AgentSpec.of(AgentSpec.Type.JAVAAGENT, jar, args);
                Declaration declaration = new Declaration(agent, targets(json, "before"), targets(json, "after"));
                if (registered.add(realJar)) {
                    declarations.put(id, declaration);
                } else {
                    Log.warn("[LaunchRedirector] Agent already registered, skipping " + file + ": " + jar);
                }
            } catch (Exception e) {
                Log.warn("[LaunchRedirector] Ignoring agent for " + id + " in " + file + ": " + e);
            }
        });
        return order(declarations);
    }

    private static String requireString(Object value, String key) {
        if (!(value instanceof String text) || text.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("Invalid string for " + key);
        }
        return text;
    }

    private static Set<String> targets(JSONObject json, String key) {
        if (!json.has(key)) {
            return Set.of();
        }
        if (!(json.opt(key) instanceof JSONArray array)) {
            throw new IllegalArgumentException(key + " must be an array of mod IDs");
        }
        Set<String> ids = new HashSet<>();
        for (int i = 0; i < array.length(); i++) {
            String id = requireString(array.opt(i), key);
            if (id.isBlank()) {
                throw new IllegalArgumentException("Empty mod ID in " + key);
            }
            ids.add(id);
        }
        return ids;
    }

    /** Track the real file for deduplication but keep the mod's path for the agent's class path. */
    private static Path validateAgentJar(Path directory, Path jar) throws IOException {
        if (!jar.startsWith(directory) || !Files.isRegularFile(jar)) {
            throw new IllegalArgumentException("Expected a jar inside the mod directory: " + jar);
        }
        Path realJar = jar.toRealPath();
        if (!realJar.startsWith(directory.toRealPath())) {
            throw new IllegalArgumentException("Agent link points outside the mod directory: " + jar);
        }
        // The VM splits -javaagent at the first '=' before handing the rest to premain.
        if (jar.toString().contains("=")) {
            throw new IllegalArgumentException("Agent path contains '=': " + jar);
        }
        try (JarFile file = new JarFile(jar.toFile())) {
            var manifest = file.getManifest();
            String premain = manifest == null ? null : manifest.getMainAttributes().getValue("Premain-Class");
            if (premain == null || premain.isBlank() || LaunchRedirector.class.getName().equals(premain.trim())) {
                throw new IllegalArgumentException("Missing or invalid Premain-Class in " + jar);
            }
        }
        return realJar;
    }

    private static List<AgentSpec> order(Map<String, Declaration> declarations) {
        Map<String, Set<String>> prerequisites = new TreeMap<>();
        declarations.keySet().forEach(id -> prerequisites.put(id, new TreeSet<>()));
        declarations.forEach((id, declaration) -> {
            for (String target : declaration.before()) {
                if (declarations.containsKey(target)) {
                    prerequisites.get(target).add(id);
                }
            }
            for (String target : declaration.after()) {
                if (declarations.containsKey(target)) {
                    prerequisites.get(id).add(target);
                }
            }
        });

        Set<String> ordered = new LinkedHashSet<>();
        Set<String> visiting = new LinkedHashSet<>();
        for (String id : prerequisites.keySet()) {
            visit(id, prerequisites, visiting, ordered);
        }
        return ordered.stream().map(id -> declarations.get(id).agent()).toList();
    }

    /** Visit IDs in lexical order. Drop just the edge closing a cycle, keeping downstream constraints. */
    private static void visit(String id, Map<String, Set<String>> prerequisites,
                              Set<String> visiting, Set<String> ordered) {
        if (ordered.contains(id)) {
            return;
        }
        if (!visiting.add(id)) {
            Log.warn("[LaunchRedirector] Ignoring cyclic agent dependency: " + visiting + " -> " + id);
            return;
        }
        for (String dependency : prerequisites.get(id)) {
            visit(dependency, prerequisites, visiting, ordered);
        }
        visiting.remove(id);
        ordered.add(id);
    }
}
