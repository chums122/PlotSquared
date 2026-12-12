/*
 * PlotSquared, a land and world management plugin for Minecraft.
 * Copyright (C) IntellectualSites <https://intellectualsites.com>
 * Copyright (C) IntellectualSites team and contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package com.plotsquared.core.plot.expiration;

import com.plotsquared.core.PlotSquared;
import com.plotsquared.core.configuration.Settings;
import com.plotsquared.core.generator.HybridUtils;
import com.plotsquared.core.plot.Plot;
import com.plotsquared.core.plot.flag.implementations.AnalysisFlag;
import com.plotsquared.core.util.MathMan;
import com.plotsquared.core.util.query.PlotQuery;
import com.plotsquared.core.util.task.RunnableVal;
import com.plotsquared.core.util.task.TaskManager;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.File;
import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public class PlotAnalysis {

    private static final Logger LOGGER = LogManager.getLogger("PlotSquared/" + PlotAnalysis.class.getSimpleName());

    public static volatile boolean running = false;
    public int changes;
    public int faces;
    public int data;
    public int air;
    public int variety;
    public int changes_sd;
    public int faces_sd;
    public int data_sd;
    public int air_sd;
    public int variety_sd;

    public static PlotAnalysis getAnalysis(Plot plot, Settings.Auto_Clear settings) {
        final List<Integer> values = plot.getFlag(AnalysisFlag.class);
        if (values.size() >= 10) {
            PlotAnalysis analysis = new PlotAnalysis();
            analysis.changes = values.get(0); // 2126
            analysis.faces = values.get(1); // 90
            analysis.data = values.get(2); // 0
            analysis.air = values.get(3); // 19100
            analysis.variety = values.get(4); // 266

            analysis.changes_sd = values.get(5); // 2104
            analysis.faces_sd = values.get(6); // 89
            analysis.data_sd = values.get(7); // 0
            analysis.air_sd = values.get(8); // 18909
            analysis.variety_sd = values.get(9); // 263

            return analysis;
        }
        return null;
    }

    public static void analyzePlot(Plot plot, RunnableVal<PlotAnalysis> whenDone) {
        PlotSquared.platform().injector().getInstance(HybridUtils.class).analyzePlot(plot, whenDone);
    }

    /**
     * This will set the optimal modifiers for the plot analysis based on the current plot ratings<br>
     * - Will be used to calibrate the threshold for plot clearing
     *
     * @param whenDone  task to run when done
     * @param threshold threshold
     */
    public static synchronized void calcOptimalModifiers(final Runnable whenDone, final double threshold) {
        if (running) {
            LOGGER.info("Calibration task already in progress!");
            return;
        }
        if (threshold <= 0 || threshold >= 1) {
            LOGGER.info("Invalid threshold provided! (Cannot be 0 or 100 as then there's no point in calibrating)");
            return;
        }
        final List<Plot> plots = PlotQuery.newQuery().allPlots().asList();
        running = true;
        TaskManager.runTaskAsync(() -> {
            List<Plot> locked = new ArrayList<>();
            try {
                if (!Settings.Enabled_Components.RATING_CACHE) {
                    for (Plot plot : plots) {
                        plot.loadRatings();
                    }
                }
                plots.removeIf(plot -> plot.getSettings().getRatings() == null
                        || plot.getSettings().getRatings().isEmpty());
                if (plots.size() < 3) {
                    LOGGER.info("Calibration requires at least three rated plots");
                    return;
                }
                for (Plot plot : plots) {
                    plot.addRunning();
                    locked.add(plot);
                }

                int[] changes = new int[plots.size()];
                int[] faces = new int[plots.size()];
                int[] data = new int[plots.size()];
                int[] air = new int[plots.size()];
                int[] variety = new int[plots.size()];

                int[] changes_sd = new int[plots.size()];
                int[] faces_sd = new int[plots.size()];
                int[] data_sd = new int[plots.size()];
                int[] air_sd = new int[plots.size()];
                int[] variety_sd = new int[plots.size()];

                final int[] ratings = new int[plots.size()];

                // Wait on the worker only. The analysis callback can run on the server thread.
                PlotAnalysis[] samples = new PlotAnalysis[plots.size()];
                for (int i = 0; i < plots.size(); i++) {
                    Plot plot = plots.get(i);
                    ratings[i] = (int) ((plot.getAverageRating() + plot.getSettings().getRatings().size()) * 100);
                    CompletableFuture<PlotAnalysis> result = new CompletableFuture<>();
                    TaskManager.runTask(() -> {
                        try {
                            analyzePlot(plot, new RunnableVal<>() {
                                @Override
                                public void run(PlotAnalysis value) {
                                    result.complete(value);
                                }
                            });
                        } catch (RuntimeException failure) {
                            result.completeExceptionally(failure);
                        }
                    });
                    PlotAnalysis analysis = result.get(5, TimeUnit.MINUTES);
                    if (analysis == null) {
                        LOGGER.warn("Calibration cancelled because analysis failed for {}", plot);
                        return;
                    }
                    samples[i] = analysis;
                    changes[i] = analysis.changes;
                    faces[i] = analysis.faces;
                    data[i] = analysis.data;
                    air[i] = analysis.air;
                    variety[i] = analysis.variety;

                    changes_sd[i] = analysis.changes_sd;
                    faces_sd[i] = analysis.faces_sd;
                    data_sd[i] = analysis.data_sd;
                    air_sd[i] = analysis.air_sd;
                    variety_sd[i] = analysis.variety_sd;
                }

                LOGGER.info("- Calculating rankings");

                int[] rankRatings = rank(ratings);
                int n = rankRatings.length;

                int optimalIndex = (int) Math.round((1 - threshold) * (n - 1));

                LOGGER.info("- Calculating rank correlation: ");
                LOGGER.info(
                        "- The analyzed plots which were processed and put into bulk data will be compared and correlated to the plot ranking");
                LOGGER.info(
                        "- The calculated correlation constant will then be used to calibrate the threshold for auto plot clearing");

                Settings.Auto_Clear settings = new Settings.Auto_Clear();

                settings.CALIBRATION.CHANGES = weight(changes, rankRatings);
                settings.CALIBRATION.FACES = weight(faces, rankRatings);
                settings.CALIBRATION.DATA = weight(data, rankRatings);
                settings.CALIBRATION.AIR = weight(air, rankRatings);
                settings.CALIBRATION.VARIETY = weight(variety, rankRatings);
                settings.CALIBRATION.CHANGES_SD = weight(changes_sd, rankRatings);
                settings.CALIBRATION.FACES_SD = weight(faces_sd, rankRatings);
                settings.CALIBRATION.DATA_SD = weight(data_sd, rankRatings);
                settings.CALIBRATION.AIR_SD = weight(air_sd, rankRatings);
                settings.CALIBRATION.VARIETY_SD = weight(variety_sd, rankRatings);

                int[] complexity = new int[n];

                LOGGER.info("Calculating threshold");

                for (int i = 0; i < n; i++) {
                    complexity[i] = samples[i].getComplexity(settings);
                }
                Arrays.sort(complexity);
                settings.THRESHOLD = complexity[n - 1 - optimalIndex];

                if (settings.THRESHOLD <= 0) {
                    LOGGER.warn("Insufficient plot variation for a positive expiry threshold. Settings unchanged.");
                    return;
                }
                TaskManager.runTask(() -> {
                    saveCalibration(PlotSquared.get().getConfigFile(), settings);
                    whenDone.run();
                });
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (ExecutionException | TimeoutException | RuntimeException failure) {
                LOGGER.error("Plot calibration failed", failure);
            } finally {
                locked.forEach(Plot::removeRunning);
                running = false;
            }
        });
    }

    static void saveCalibration(File file, Settings.Auto_Clear result) {
        if (!file.getName().equals("settings.yml")) {
            throw new IllegalArgumentException("Calibration can only be saved to settings.yml");
        }
        // A nonpositive threshold disables analysis entirely and can expire every inactive claim.
        if (result.THRESHOLD <= 0) {
            throw new IllegalArgumentException("Calibration requires a positive threshold");
        }
        var previous = Settings.AUTO_CLEAR.get("auto-calibrated");
        if (previous != null) {
            result.CONFIRMATION = previous.CONFIRMATION;
            result.DAYS = previous.DAYS;
            result.DELETE_IF_OWNER_IS_UNKNOWN = previous.DELETE_IF_OWNER_IS_UNKNOWN;
            result.REQUIRED_PLOTS = previous.REQUIRED_PLOTS;
            result.SKIP_ACCOUNT_AGE_DAYS = previous.SKIP_ACCOUNT_AGE_DAYS;
            result.WORLDS = new ArrayList<>(previous.WORLDS);
        }
        Settings.AUTO_CLEAR.put("auto-calibrated", result);
        try {
            Settings.save(file);
        } catch (RuntimeException failure) {
            Settings.AUTO_CLEAR.getInstances().remove(result);
            if (previous != null) {
                Settings.AUTO_CLEAR.put("auto-calibrated", previous);
            }
            throw failure;
        }
    }

    private static int weight(int[] values, int[] ratingRanks) {
        double mean = MathMan.getMean(values);
        if (mean == 0) {
            return 0;
        }
        if (Arrays.stream(values).allMatch(value -> value == values[0])) {
            return 0;
        }
        int[] ranks = rank(values);
        double squaredDistance = 0;
        for (int i = 0; i < values.length; i++) {
            double delta = ranks[i] - ratingRanks[i];
            squaredDistance += delta * delta;
        }
        double n = values.length;
        double factor = 1 - 6 * squaredDistance / (n * (n * n - 1));
        return (int) (factor * 1000 / mean);
    }

    public static void logln(Object obj) {
        LOGGER.info("" + log(obj));
    }

    public static String log(Object obj) {
        StringBuilder result = new StringBuilder();
        if (obj.getClass().isArray()) {
            String prefix = "";

            for (int i = 0; i < Array.getLength(obj); i++) {
                result.append(prefix).append(log(Array.get(obj, i)));
                prefix = ",";
            }
            return "( " + result + " )";
        } else if (obj instanceof List<?>) {
            String prefix = "";
            for (Object element : (List<?>) obj) {
                result.append(prefix).append(log(element));
                prefix = ",";
            }
            return "[ " + result + " ]";
        } else {
            return obj.toString();
        }
    }

    /**
     * Get correlation coefficient.
     *
     * @param n   n
     * @param sum sum
     * @return result
     */
    public static double getCC(int n, int sum) {
        return 1 - 6 * (double) sum / (n * ((double) n * n - 1));
    }

    /**
     * Calls {@code Arrays.stream(array).sum()}
     *
     * @param array array
     * @return sum
     */
    public static int sum(int[] array) {
        return Arrays.stream(array).sum();
    }

    /**
     * A simple array squaring algorithm.
     * - Used for calculating the variance
     *
     * @param array array
     * @return result
     */
    public static int[] square(int[] array) {
        array = array.clone();
        for (int i = 0; i < array.length; i++) {
            array[i] *= array[i];
        }
        return array;
    }

    /**
     * An optimized lossy standard deviation algorithm.
     *
     * @param ranks ranks
     * @return result
     */
    public static int[] getSD(int[]... ranks) {
        if (ranks.length == 0) {
            return null;
        }
        int[] result = new int[ranks[0].length];
        for (int j = 0; j < ranks[0].length; j++) {
            int sum = 0;
            for (int[] rank : ranks) {
                sum += rank[j];
            }
            int mean = sum / ranks.length;
            int sd = 0;
            for (int[] rank : ranks) {
                int value = rank[j];
                sd += value < mean ? mean - value : value - mean;
            }
            result[j] = sd;
        }
        return result;
    }

    /**
     * An optimized algorithm for ranking a very specific set of inputs<br>
     * - Input is an array of int with a max size of 102400<br>
     * - A reduced sample space allows for sorting (and ranking in this case) in linear time
     *
     * @param input input
     * @return result
     */
    public static int[] rank(int[] input) {
        // A 256 x 256 plot can exceed the counting sort range.
        if (Arrays.stream(input).anyMatch(value -> value < 0 || value >= 102400)) {
            Integer[] indices = new Integer[input.length];
            Arrays.setAll(indices, i -> i);
            Arrays.sort(indices, java.util.Comparator.comparingInt(i -> input[i]));
            int[] ranks = new int[input.length];
            for (int i = 0; i < indices.length; i++) {
                ranks[indices[i]] = input.length - i;
            }
            return ranks;
        }
        return rank(input, 102400);
    }

    /**
     * An optimized algorithm for ranking a very specific set of inputs
     *
     * @param input input
     * @param size  size
     * @return result
     */
    public static int[] rank(int[] input, int size) {
        int[] cache = new int[size];
        int max = 0;
        if (input.length < size) {
            for (int value : input) {
                if (value > max) {
                    max = value;
                }
                cache[value]++;
            }
        } else {
            max = cache.length - 1;
            for (int value : input) {
                cache[value]++;
            }
        }
        int last = 0;
        for (int i = max; i >= 0; i--) {
            if (cache[i] != 0) {
                cache[i] += last;
                last = cache[i];
                if (last == input.length) {
                    break;
                }
            }
        }

        int[] ranks = new int[input.length];
        for (int i = 0; i < input.length; i++) {
            int index = input[i];
            ranks[i] = cache[index];
            cache[index]--;
        }
        return ranks;
    }

    @SuppressWarnings("unchecked")
    public static void sort(int[] input) {
        int SIZE = 10;
        List<Integer>[] bucket = new ArrayList[SIZE];
        for (int i = 0; i < bucket.length; i++) {
            bucket[i] = new ArrayList<>();
        }
        boolean maxLength = false;
        int placement = 1;
        while (!maxLength) {
            maxLength = true;
            for (Integer i : input) {
                int tmp = i / placement;
                bucket[tmp % SIZE].add(i);
                if (maxLength && tmp > 0) {
                    maxLength = false;
                }
            }
            int a = 0;
            for (int b = 0; b < SIZE; b++) {
                for (Integer i : bucket[b]) {
                    input[a++] = i;
                }
                bucket[b].clear();
            }
            placement *= SIZE;
        }
    }

    public List<Integer> asList() {
        return Arrays
                .asList(this.changes, this.faces, this.data, this.air, this.variety, this.changes_sd,
                        this.faces_sd, this.data_sd, this.air_sd, this.variety_sd
                );
    }

    public int getComplexity(Settings.Auto_Clear settings) {
        Settings.Auto_Clear.CALIBRATION modifiers = settings.CALIBRATION;
        // One analysis may be evaluated against several independently calibrated tasks.
        double score = (double) changes * modifiers.CHANGES + (double) faces * modifiers.FACES
                + (double) data * modifiers.DATA + (double) air * modifiers.AIR
                + (double) variety * modifiers.VARIETY + (double) changes_sd * modifiers.CHANGES_SD
                + (double) faces_sd * modifiers.FACES_SD + (double) data_sd * modifiers.DATA_SD
                + (double) air_sd * modifiers.AIR_SD + (double) variety_sd * modifiers.VARIETY_SD;
        return (int) score;
    }

}
