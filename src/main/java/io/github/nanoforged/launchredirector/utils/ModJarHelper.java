package io.github.nanoforged.launchredirector.utils;

import io.github.nanoforged.launchredirector.api.ILaunchConfigPlugin;
import io.github.nanoforged.launchredirector.api.model.EnabledMod;
import lombok.experimental.UtilityClass;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarFile;
import java.util.stream.Collectors;

@UtilityClass
public final class ModJarHelper {
    private static final String SPI_SERVICE_PATH = "META-INF/services/" + ILaunchConfigPlugin.class.getName();
    private static final String MODS_PATH_PROP = "com.fs.starfarer.settings.paths.mods";

    /** Discover once, before filtering for either SPI plugins or child JVM agents. */
    public static Map<String, EnabledMod> getEnabledMods(Path modsDir) {
        if (modsDir == null || !Files.isDirectory(modsDir)) {
            Log.warn("[LaunchRedirector] Mods directory not found: " + modsDir);
            return Map.of();
        }

        Set<String> enabledIds = getEnabledModIds(modsDir.resolve("enabled_mods.json"));
        if (enabledIds.isEmpty()) {
            return Map.of();
        }

        Map<String, EnabledMod> mods = new LinkedHashMap<>();
        try (var entries = Files.list(modsDir.toAbsolutePath().normalize())) {
            entries.filter(Files::isDirectory).sorted().forEach(dir -> readMod(dir, enabledIds, mods));
        } catch (IOException | UncheckedIOException e) {
            Log.warn("[LaunchRedirector] Cannot list mods directory " + modsDir + ": " + e);
        }
        return Collections.unmodifiableMap(mods);
    }

    private static Set<String> getEnabledModIds(Path file) {
        try {
            JSONArray ids = readJson(file).getJSONArray("enabledMods");
            Set<String> result = new HashSet<>();
            for (int i = 0; i < ids.length(); i++) {
                if (ids.opt(i) instanceof String id && !id.isBlank()) {
                    result.add(id);
                }
            }
            return result;
        } catch (Exception e) {
            Log.warn("[LaunchRedirector] Cannot read " + file + ": " + e);
            return Set.of();
        }
    }

    private static void readMod(Path directory, Set<String> enabledIds, Map<String, EnabledMod> mods) {
        Path info = directory.resolve("mod_info.json");
        if (!Files.isRegularFile(info)) {
            return;
        }
        try {
            JSONObject json = readJson(info);
            if (!(json.opt("id") instanceof String id) || !enabledIds.contains(id)) {
                return;
            }
            if (mods.containsKey(id)) {
                Log.warn("[LaunchRedirector] Duplicate mod ID " + id + " in " + directory
                        + ", keeping " + mods.get(id).directory());
                return;
            }
            mods.put(id, new EnabledMod(directory, collectJars(directory, json.optJSONArray("jars"))));
        } catch (Exception e) {
            Log.warn("[LaunchRedirector] Cannot read " + info + ": " + e);
        }
    }

    private static List<Path> collectJars(Path directory, JSONArray entries) {
        if (entries == null) {
            return List.of();
        }
        Set<Path> jars = new LinkedHashSet<>();
        for (int i = 0; i < entries.length(); i++) {
            if (!(entries.opt(i) instanceof String name)) {
                continue;
            }
            try {
                Path jar = directory.resolve(name).normalize();
                if (Files.isRegularFile(jar)) {
                    jars.add(jar);
                }
            } catch (InvalidPathException e) {
                Log.warn("[LaunchRedirector] Invalid jar path in " + directory + ": " + e);
            }
        }
        return List.copyOf(jars);
    }

    /** Starsector JSON supports # comments. A # inside a string is data, including in agent args. */
    static JSONObject readJson(Path file) throws IOException, JSONException {
        String text = Files.readString(file);
        if (text.indexOf('#') >= 0) {
            text = text.lines().map(ModJarHelper::stripComment).collect(Collectors.joining("\n"));
        }
        return new JSONObject(text);
    }

    private static String stripComment(String line) {
        char quote = 0;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (quote != 0) {
                if (c == '\\') {
                    i++;
                } else if (c == quote) {
                    quote = 0;
                }
            } else if (c == '"' || c == '\'') {
                quote = c;
            } else if (c == '#') {
                return line.substring(0, i);
            }
        }
        return line;
    }

    /** Existing SPI-only view for callers that just need plugin jars. */
    public static List<ModSpec> getModSpecs(Path modsDir) {
        return collectSpiMods(getEnabledMods(modsDir));
    }

    static List<ModSpec> collectSpiMods(Map<String, EnabledMod> mods) {
        List<ModSpec> result = new ArrayList<>();
        mods.forEach((id, mod) -> {
            List<Path> jars = mod.jars().stream().filter(ModJarHelper::hasSpiService).toList();
            if (!jars.isEmpty()) {
                result.add(new ModSpec(id, jars));
            }
        });
        return List.copyOf(result);
    }

    private static boolean hasSpiService(Path jar) {
        try (JarFile jf = new JarFile(jar.toFile())) {
            return jf.getJarEntry(SPI_SERVICE_PATH) != null;
        } catch (IOException e) {
            Log.warn("[LaunchRedirector] Cannot open mod jar " + jar + ": " + e);
            return false;
        }
    }

    /** Resolve once before running any plugin that might rewrite the property. */
    public static Path resolveModsDir(Path workingDir) {
        String prop = System.getProperty(MODS_PATH_PROP);
        if (prop != null && !prop.isBlank()) {
            return Path.of(prop);
        }
        return workingDir != null ? workingDir.resolve("mods") : Path.of("mods");
    }

    public record ModSpec(String id, List<Path> jars) {
    }
}
