package dev.donutvision;

import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

/** Tiny client-only settings file: .minecraft/config/donutvision.properties */
public final class ClientSettings {
    private static final Path FILE = FabricLoader.getInstance().getConfigDir().resolve("donutvision.properties");

    private ClientSettings() { }

    public static void load() {
        if (!Files.isRegularFile(FILE)) return;
        Properties data = new Properties();
        try (InputStream input = Files.newInputStream(FILE)) {
            data.load(input);
            DonutVisionClient.setEspEnabled(Boolean.parseBoolean(data.getProperty("espEnabled", "false")));
            DonutVisionClient.setBlockTracers(Boolean.parseBoolean(data.getProperty("blockTracers", "true")));
            DonutVisionClient.setSpawnerEspEnabled(Boolean.parseBoolean(data.getProperty("spawnerEsp", "false")));
            DonutVisionClient.setCrystalEspEnabled(Boolean.parseBoolean(data.getProperty("crystalEsp", "false")));
            PlayerEsp.setEnabled(Boolean.parseBoolean(data.getProperty("playerEsp", "false")));
            PlayerEsp.setTracers(Boolean.parseBoolean(data.getProperty("playerTracers", "true")));
            BlockEsp.setRadius(parseInt(data.getProperty("radius"), 24));
            PlayerEsp.setRadius(parseInt(data.getProperty("playerRadius"), BlockEsp.UNLIMITED));
            BlockEsp.setMode(parseInt(data.getProperty("mode"), 0));
            Freecam.setSpeed(parseDouble(data.getProperty("speed"), 0.42));
            AutoAttack.setInterval(parseInt(data.getProperty("autoAttackIntervalMs"), 800));
            // Smart placement, like the attack macro, starts OFF after launch.
            SchematicAssist.setSnapRadius(parseDouble(data.getProperty("printerRadius", "4.25"), 4.25));
            SchematicAssist.setPlaceRate(parseInt(data.getProperty("printerPlaceRate"), 20));
            SchematicAssist.setAirFirst(Boolean.parseBoolean(data.getProperty("printerAirFirst", "true")));
            SchematicAssist.setAirPlaceEnabled(Boolean.parseBoolean(data.getProperty("printerAirPlace", "false")));
            // The macro deliberately starts OFF on each game launch.
            BaseFinder.setRadius(parseInt(data.getProperty("baseRange"), 192));
            BaseFinder.setMinScore(parseInt(data.getProperty("baseMinScore"), 24));
            BaseFinder.setYRange(parseInt(data.getProperty("baseMinY"), -64),
                    parseInt(data.getProperty("baseMaxY"), 0));
            BaseFinder.setTracers(Boolean.parseBoolean(data.getProperty("baseTracers", "true")));
            BaseFinder.setAlerts(Boolean.parseBoolean(data.getProperty("baseAlerts", "true")));
            BaseFinder.setEnabled(Boolean.parseBoolean(data.getProperty("baseFinder", "false")));
            for (BlockEsp.Filter filter : BlockEsp.Filter.values()) {
                BlockEsp.setFilter(filter, Boolean.parseBoolean(data.getProperty("block." + filter.name(), "true")));
            }
        } catch (IOException | IllegalArgumentException e) {
            System.err.println("[DonutVision] Unable to load settings: " + e.getMessage());
        }
    }

    public static void save() {
        Properties data = new Properties();
        data.setProperty("espEnabled", Boolean.toString(DonutVisionClient.espEnabled()));
        data.setProperty("printerRadius", Double.toString(SchematicAssist.snapRadius()));
        data.setProperty("printerPlaceRate", Integer.toString(SchematicAssist.placeRate()));
        data.setProperty("printerAirFirst", Boolean.toString(SchematicAssist.airFirst()));
        data.setProperty("printerAirPlace", Boolean.toString(SchematicAssist.airPlaceEnabled()));
        data.setProperty("blockTracers", Boolean.toString(DonutVisionClient.blockTracers()));
        data.setProperty("spawnerEsp", Boolean.toString(DonutVisionClient.spawnerEspEnabled()));
        data.setProperty("crystalEsp", Boolean.toString(DonutVisionClient.crystalEspEnabled()));
        data.setProperty("playerEsp", Boolean.toString(PlayerEsp.enabled()));
        data.setProperty("playerTracers", Boolean.toString(PlayerEsp.tracers()));
        data.setProperty("radius", Integer.toString(BlockEsp.radius()));
        data.setProperty("playerRadius", Integer.toString(PlayerEsp.radius()));
        data.setProperty("mode", Integer.toString(BlockEsp.mode()));
        data.setProperty("speed", Double.toString(Freecam.speed()));
        data.setProperty("autoAttackIntervalMs", Integer.toString(AutoAttack.intervalMs()));
        data.setProperty("baseFinder", Boolean.toString(BaseFinder.enabled()));
        data.setProperty("baseTracers", Boolean.toString(BaseFinder.tracers()));
        data.setProperty("baseAlerts", Boolean.toString(BaseFinder.alerts()));
        data.setProperty("baseRange", Integer.toString(BaseFinder.radius()));
        data.setProperty("baseMinScore", Integer.toString(BaseFinder.minScore()));
        data.setProperty("baseMinY", Integer.toString(BaseFinder.minY()));
        data.setProperty("baseMaxY", Integer.toString(BaseFinder.maxY()));
        for (BlockEsp.Filter filter : BlockEsp.Filter.values()) {
            data.setProperty("block." + filter.name(), Boolean.toString(BlockEsp.filterEnabled(filter)));
        }
        try {
            Files.createDirectories(FILE.getParent());
            try (OutputStream out = Files.newOutputStream(FILE)) {
                data.store(out, "DonutVision client configuration");
            }
        } catch (IOException e) {
            System.err.println("[DonutVision] Unable to save settings: " + e.getMessage());
        }
    }

    private static int parseInt(String s, int fallback) {
        try { return Integer.parseInt(s); } catch (NumberFormatException e) { return fallback; }
    }

    private static double parseDouble(String s, double fallback) {
        try { return Double.parseDouble(s); } catch (NumberFormatException e) { return fallback; }
    }
}
