package io.github.nanoforged.launchredirector.api.model;

import java.nio.file.Path;
import java.util.List;

/** An enabled mod's absolute directory and existing jars from mod_info.json, in declaration order. */
public record EnabledMod(Path directory, List<Path> jars) {
    public EnabledMod {
        jars = List.copyOf(jars);
    }
}
