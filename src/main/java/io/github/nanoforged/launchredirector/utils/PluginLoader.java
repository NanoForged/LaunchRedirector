package io.github.nanoforged.launchredirector.utils;

import io.github.nanoforged.launchredirector.LaunchRedirector;
import io.github.nanoforged.launchredirector.api.ILaunchConfigPlugin;
import io.github.nanoforged.launchredirector.api.LaunchContext;
import io.github.nanoforged.launchredirector.api.model.EnabledMod;

import java.io.IOException;
import java.lang.instrument.Instrumentation;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.jar.JarFile;

/**
 * Prepares the child agents, then runs the {@link ILaunchConfigPlugin} chain over the launch context.
 * Only SPI jars need to be appended to the launcher via {@link Instrumentation}.
 */
public final class PluginLoader {

    /** Appended mod jars are remembered so a repeated chain run does not re-append them. */
    private static final Set<Path> APPENDED_JARS = new HashSet<>();

    private PluginLoader() {
    }

    public static LaunchContext applyPlugins(LaunchContext ctx) {
        Path modsDir = ModJarHelper.resolveModsDir(ctx.getWorkingDirectory());
        Map<String, EnabledMod> mods = ModJarHelper.getEnabledMods(modsDir);
        LaunchContext initial = ctx.toBuilder()
                .clearEnabledMods().enabledMods(mods)
                .javaAgents(ModAgentLoader.collect(mods, ctx.getJavaAgents()))
                .build();

        List<ModJarHelper.ModSpec> modSpecs = ModJarHelper.collectSpiMods(mods);
        if (modSpecs.isEmpty()) {
            return initial;
        }
        Instrumentation inst = LaunchRedirector.getInstrumentation();
        if (inst == null) {
            throw new IllegalStateException("Instrumentation unavailable");
        }

        appendModJars(inst, modSpecs);

        List<ILaunchConfigPlugin> plugins = loadPlugins();
        Map<String, Integer> registry = Map.copyOf(resolvePriorities(plugins));
        List<ILaunchConfigPlugin> ordered = orderPlugins(plugins, registry);

        for (ILaunchConfigPlugin plugin : ordered) {
            safeRun("preProcess", plugin, () -> plugin.preProcess(registry));
        }

        LaunchContext last = initial;
        for (ILaunchConfigPlugin plugin : ordered) {
            LaunchContext next = safeProcess(plugin, last);
            if (next != null && next != last) {
                last = next;
            }
        }

        for (ILaunchConfigPlugin plugin : ordered) {
            LaunchContext finalContext = last;
            safeRun("postProcess", plugin, () -> plugin.postProcess(finalContext));
        }

        return last;
    }

    private static List<ILaunchConfigPlugin> loadPlugins() {
        List<ILaunchConfigPlugin> plugins = new ArrayList<>();
        var providers = ServiceLoader.load(ILaunchConfigPlugin.class, ClassLoader.getSystemClassLoader()).iterator();
        while (true) {
            try {
                // hasNext() can already link a provider class whose dependencies are missing.
                if (!providers.hasNext()) {
                    return plugins;
                }
                plugins.add(providers.next());
            } catch (ServiceConfigurationError | LinkageError e) {
                Log.warn("[LaunchRedirector] Cannot load launch config plugin: " + describe(e));
            }
        }
    }

    private static synchronized void appendModJars(Instrumentation inst, List<ModJarHelper.ModSpec> modSpecs) {
        for (ModJarHelper.ModSpec modSpec : modSpecs) {
            for (Path jar : modSpec.jars()) {
                if (APPENDED_JARS.contains(jar)) {
                    continue;
                }
                try (JarFile jf = new JarFile(jar.toFile())) {
                    inst.appendToSystemClassLoaderSearch(jf);
                    APPENDED_JARS.add(jar);
                    Log.info("[LaunchRedirector] Appended SPI mod jar to system classpath: " + jar);
                } catch (IOException e) {
                    Log.error("[LaunchRedirector] Failed to append SPI mod jar " + jar, e);
                }
            }
        }
    }

    /**
     * Resolves every plugin's priority up front into a {@code class name -> priority} lookup table. A
     * plugin whose {@code getPriority()} throws is still kept, at the default priority, because
     * dropping it silently would be worse than running it late.
     */
    private static Map<String, Integer> resolvePriorities(List<ILaunchConfigPlugin> plugins) {
        Map<String, Integer> registry = new HashMap<>();
        for (ILaunchConfigPlugin plugin : plugins) {
            String name = plugin.getClass().getName();
            int priority;
            try {
                priority = plugin.getPriority();
            } catch (Throwable t) {
                priority = ILaunchConfigPlugin.DEFAULT_PRIORITY;
                Log.warn("[LaunchRedirector] Plugin " + name + " threw from getPriority(), using "
                        + priority + ": " + describe(t));
            }
            if (registry.putIfAbsent(name, priority) != null) {
                Log.warn("[LaunchRedirector] Duplicate plugin class in chain, keeping the first: " + name);
            }
        }
        return registry;
    }

    /**
     * Sorts deterministically in ascending priority (higher runs later): duplicate service entries
     * collapse to one instance, and class name breaks priority ties because {@link ServiceLoader}
     * iteration order is not guaranteed, so the same mod set could otherwise order differently on
     * every run.
     */
    private static List<ILaunchConfigPlugin> orderPlugins(List<ILaunchConfigPlugin> plugins,
                                                         Map<String, Integer> registry) {
        Map<String, ILaunchConfigPlugin> byName = new HashMap<>();
        for (ILaunchConfigPlugin plugin : plugins) {
            byName.putIfAbsent(plugin.getClass().getName(), plugin);
        }

        List<ILaunchConfigPlugin> ordered = new ArrayList<>(byName.values());
        ordered.sort(Comparator
                .comparingInt((ILaunchConfigPlugin p) -> registry.getOrDefault(
                        p.getClass().getName(), ILaunchConfigPlugin.DEFAULT_PRIORITY))
                .thenComparing(p -> p.getClass().getName()));
        return ordered;
    }

    /**
     * Runs one {@code process} step. The mutable context handed to the plugin is discarded on failure,
     * so a plugin that mutates and then throws cannot leave a partially applied configuration; the
     * previous context is kept instead of aborting the relaunch.
     */
    private static LaunchContext safeProcess(ILaunchConfigPlugin plugin, LaunchContext previous) {
        String name = plugin.getClass().getName();
        try {
            Log.info("[LaunchRedirector] Applying launch config: " + name);
            LaunchContext next = plugin.process(previous.toMutable());
            if (next == null) {
                Log.warn("[LaunchRedirector] Plugin " + name + " returned null, keeping previous context.");
            } else if (!next.getEnabledMods().equals(previous.getEnabledMods())) {
                // A plugin may construct a new context from scratch. Discovery is fixed for this launch.
                return next.toBuilder().clearEnabledMods().enabledMods(previous.getEnabledMods()).build();
            }
            return next;
        } catch (Throwable t) {
            Log.warn("[LaunchRedirector] Error on " + name + " processing, keeping previous context: "
                    + describe(t));
            Log.debug("[LaunchRedirector] Stack trace for " + name, t);
            return null;
        }
    }

    private static void safeRun(String phase, ILaunchConfigPlugin plugin, Runnable action) {
        try {
            Log.info("[LaunchRedirector] " + phase + " for " + plugin.getClass().getName());
            action.run();
        } catch (Throwable t) {
            Log.warn("[LaunchRedirector] Error on " + plugin.getClass().getName() + " " + phase + ": "
                    + describe(t));
            Log.debug("[LaunchRedirector] Stack trace for " + plugin.getClass().getName(), t);
        }
    }

    private static String describe(Throwable t) {
        String message = t.getMessage();
        return message == null || message.isBlank()
                ? t.getClass().getName()
                : t.getClass().getName() + ": " + message;
    }
}
