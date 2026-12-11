package com.roadtrip.corridor;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/** Loads the bundled trip packs from src/main/assets once per test run. */
final class TripPacks {
    private static final Map<String, String> CACHE = new HashMap<>();

    private TripPacks() {}

    static TripData load(boolean southbound, boolean pacificHighway) throws Exception {
        String file = TripData.packFile(southbound, pacificHighway);
        String json;
        synchronized (CACHE) {
            json = CACHE.get(file);
            if (json == null) {
                json = new String(Files.readAllBytes(assets().resolve(file)), StandardCharsets.UTF_8);
                CACHE.put(file, json);
            }
        }
        return new TripData(json, southbound, Collections.emptyList());
    }

    private static Path assets() {
        for (String candidate : new String[] {"src/main/assets", "app/src/main/assets"}) {
            Path path = Paths.get(candidate);
            if (Files.isDirectory(path)) return path;
        }
        throw new IllegalStateException("Cannot find src/main/assets from " + Paths.get("").toAbsolutePath());
    }
}
