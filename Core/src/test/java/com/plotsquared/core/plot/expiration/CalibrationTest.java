package com.plotsquared.core.plot.expiration;

import com.plotsquared.core.configuration.Config;
import com.plotsquared.core.configuration.Settings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class CalibrationTest {
    @Test
    void savesOnlySettingsAndPreservesPerTaskValues(@TempDir Path directory) throws Exception {
        var original = Settings.AUTO_CLEAR;
        var platform = Settings.PLATFORM;
        var aliases = Settings.Enabled_Components.TAB_COMPLETED_ALIASES;
        try {
            Settings.PLATFORM = "Bukkit";
            Settings.AUTO_CLEAR = new Config.ConfigBlock<>();
            var first = new Settings.Auto_Clear();
            first.CALIBRATION.FACES = 13;
            Settings.AUTO_CLEAR.put("task1", first);
            var previous = new Settings.Auto_Clear();
            previous.DAYS = 180;
            Settings.AUTO_CLEAR.put("auto-calibrated", previous);
            var result = new Settings.Auto_Clear();
            result.THRESHOLD = 123;
            result.CALIBRATION.FACES = 42;
            Path worlds = Files.writeString(directory.resolve("worlds.yml"), "worlds: {}");
            assertThrows(IllegalArgumentException.class, () -> PlotAnalysis.saveCalibration(worlds.toFile(), result));
            var settings = directory.resolve("settings.yml").toFile();
            PlotAnalysis.saveCalibration(settings, result);
            assertEquals("worlds: {}", Files.readString(worlds));
            Settings.AUTO_CLEAR = null;
            Settings.load(settings);
            assertEquals(13, Settings.AUTO_CLEAR.get("task1").CALIBRATION.FACES);
            var saved = Settings.AUTO_CLEAR.get("auto-calibrated");
            assertEquals(180, saved.DAYS);
            assertEquals(123, saved.THRESHOLD);
            assertEquals(42, saved.CALIBRATION.FACES);
        } finally {
            Settings.AUTO_CLEAR = original;
            Settings.PLATFORM = platform;
            Settings.Enabled_Components.TAB_COMPLETED_ALIASES = aliases;
        }
    }

    @Test
    void ranksLargePlotSamplesWithTheSameTieOrder() {
        assertArrayEquals(new int[]{3, 2, 4, 1}, PlotAnalysis.rank(new int[]{110000, 110000, 5, 200000}));
        assertArrayEquals(new int[]{3, 2, 4, 1}, PlotAnalysis.rank(new int[]{11, 11, 5, 20}));
    }

    @Test
    void independentWeightsDoNotReuseAResultFromAnotherExpiryTask() {
        var sample = new PlotAnalysis();
        sample.faces = 10;
        var first = new Settings.Auto_Clear();
        var second = new Settings.Auto_Clear();
        first.CALIBRATION.FACES = 5;
        second.CALIBRATION.FACES = 8;
        assertEquals(50, sample.getComplexity(first));
        assertEquals(80, sample.getComplexity(second));
        second.CALIBRATION.FACES = Integer.MAX_VALUE;
        assertEquals(Integer.MAX_VALUE, sample.getComplexity(second));
    }

    @Test
    void calibrationCannotTurnOffComplexityFiltering(@TempDir Path directory) throws Exception {
        var file = Files.writeString(directory.resolve("settings.yml"), "debug: false");
        var result = new Settings.Auto_Clear();
        for (int threshold : new int[]{0, -1, Integer.MIN_VALUE}) {
            result.THRESHOLD = threshold;
            assertThrows(IllegalArgumentException.class, () -> PlotAnalysis.saveCalibration(file.toFile(), result));
        }
        assertEquals("debug: false", Files.readString(file));
    }
}
