// src/main/java/com/sim/chatserver/config/MapReduceConfig.java
package com.sim.chatserver.config;

import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

import com.sim.chatserver.util.CommonLiteralConstants;

/**
 * Central configuration for widget-review map-reduce orchestration.
 *
 * Loads from environment variables, then defaults.
 */
public final class MapReduceConfig {

    private static final Logger log = Logger.getLogger(MapReduceConfig.class.getCanonicalName());
    private static final String ENV_REVIEW_MR_SINGLE_PASS_MAX_SELECTED = "REVIEW_MR_SINGLE_PASS_MAX_SELECTED";
    private static final String ENV_REVIEW_MR_BATCH_SIZE = "REVIEW_MR_BATCH_SIZE";
    private static final String ENV_REVIEW_MR_MIN_BATCH_SIZE = "REVIEW_MR_MIN_BATCH_SIZE";
    private static final String ENV_REVIEW_MR_MAX_PARALLEL = "REVIEW_MR_MAX_PARALLEL";
    private static final String ENV_REVIEW_MR_MAX_COVERAGE_PASSES = "REVIEW_MR_MAX_COVERAGE_PASSES";
    private static final String ENV_REVIEW_MR_EXHAUSTIVE_MODE = "REVIEW_MR_EXHAUSTIVE_MODE";
    private static final String ENV_REVIEW_MR_REBATCH_ON_CONTEXT_LIMIT = "REVIEW_MR_REBATCH_ON_CONTEXT_LIMIT";
    private static final String ENV_REVIEW_MR_RETRY_REDUCE_ON_CONTEXT_LIMIT = "REVIEW_MR_RETRY_REDUCE_ON_CONTEXT_LIMIT";
    private static final String ENV_REVIEW_MR_SINGLE_PASS_MESSAGE_MAX_CHARS = "REVIEW_MR_SINGLE_PASS_MESSAGE_MAX_CHARS";
    private static final String ENV_REVIEW_MR_SINGLE_PASS_CONTEXT_MAX_CHARS = "REVIEW_MR_SINGLE_PASS_CONTEXT_MAX_CHARS";
    private static final String ENV_REVIEW_MR_MAP_MESSAGE_MAX_CHARS = "REVIEW_MR_MAP_MESSAGE_MAX_CHARS";
    private static final String ENV_REVIEW_MR_MAP_CONTEXT_MAX_CHARS = "REVIEW_MR_MAP_CONTEXT_MAX_CHARS";
    private static final String ENV_REVIEW_MR_REDUCE_MESSAGE_MAX_CHARS = "REVIEW_MR_REDUCE_MESSAGE_MAX_CHARS";
    private static final String ENV_REVIEW_MR_REDUCE_CONTEXT_MAX_CHARS = "REVIEW_MR_REDUCE_CONTEXT_MAX_CHARS";
    private static final String ENV_REVIEW_MR_RETRY_CONTEXT_CHARS = "REVIEW_MR_RETRY_CONTEXT_CHARS";
    private static final String ENV_REVIEW_MR_RETRY_MESSAGE_MAX_CHARS = "REVIEW_MR_RETRY_MESSAGE_MAX_CHARS";
    private static final String ENV_REVIEW_MR_WORKSPACE_TIMEOUT_SECONDS = "REVIEW_MR_WORKSPACE_TIMEOUT_SECONDS";
    private static final String ENV_REVIEW_MR_WORKSPACE_MAX_RETRIES = "REVIEW_MR_WORKSPACE_MAX_RETRIES";
    private static final String ENV_REVIEW_MR_SEGMENT_PROMPT_CHARS = "REVIEW_MR_SEGMENT_PROMPT_CHARS";
    private static final String ENV_REVIEW_MR_SEGMENT_RESPONSE_CHARS = "REVIEW_MR_SEGMENT_RESPONSE_CHARS";
    private static final String ENV_REVIEW_MR_STRICT_FIXED_BATCH_MODE = "REVIEW_MR_STRICT_FIXED_BATCH_MODE";
    private static final String ENV_REVIEW_MR_FIXED_BATCH_SIZE = "REVIEW_MR_FIXED_BATCH_SIZE";
    private static final String ENV_REVIEW_MR_PROGRESS_ENABLED = "REVIEW_MR_PROGRESS_ENABLED";
    private static final String ENV_REVIEW_MR_PROGRESS_POLL_MS = "REVIEW_MR_PROGRESS_POLL_MS";
    private static final String ENV_REVIEW_MR_REDUCE_INITIAL_CHUNK_SIZE = "REVIEW_MR_REDUCE_INITIAL_CHUNK_SIZE";
    private static final String ENV_REVIEW_MR_REDUCE_MIN_CHUNK_SIZE = "REVIEW_MR_REDUCE_MIN_CHUNK_SIZE";
    private static final String ENV_REVIEW_MR_REDUCE_MAX_LEVELS = "REVIEW_MR_REDUCE_MAX_LEVELS";
    private static final String ENV_REVIEW_MR_REDUCE_CHUNK_SUMMARY_MAX_CHARS = "REVIEW_MR_REDUCE_CHUNK_SUMMARY_MAX_CHARS";
    private static final String ENV_REVIEW_MR_FINAL_REDUCE_MAX_SUMMARIES = "REVIEW_MR_FINAL_REDUCE_MAX_SUMMARIES";
    private static final String ENV_REVIEW_MR_FINAL_REDUCE_SUMMARY_MAX_CHARS = "REVIEW_MR_FINAL_REDUCE_SUMMARY_MAX_CHARS";
    private static final String ENV_REVIEW_MR_FINAL_REDUCE_MAX_ATTEMPTS = "REVIEW_MR_FINAL_REDUCE_MAX_ATTEMPTS";
    private static final String VALUE_ONE = "1";
    private static final String VALUE_ZERO = "0";
    private static final String VALUE_TRUE = CommonLiteralConstants.VALUE_TRUE;
    private static final String VALUE_FALSE = CommonLiteralConstants.VALUE_FALSE;
    private static final String VALUE_YES = CommonLiteralConstants.VALUE_YES;
    private static final String VALUE_NO = "no";
    private static final String VALUE_Y = "y";
    private static final String VALUE_N = "n";
    private static final String VALUE_ON = "on";
    private static final String VALUE_OFF = com.sim.chatserver.util.CommonLiteralConstants.VALUE_OFF;
    private static final String LOG_INVALID_INT_ENV = "Invalid integer environment value: {0}";
    private static final String TOSTRING_TEMPLATE = "MapReduceConfig{singlePassMaxSelected=%d, batchSize=%d, minBatchSize=%d, maxParallel=%d, maxCoveragePasses=%d, exhaustiveMode=%b, rebatchOnContextLimit=%b, retryReduceOnContextLimit=%b, singlePassMessageMaxChars=%d, singlePassContextMaxChars=%d, mapMessageMaxChars=%d, mapContextMaxChars=%d, reduceMessageMaxChars=%d, reduceContextMaxChars=%d, retryContextChars=%d, retryMessageMaxChars=%d, workspaceTimeout=%s, workspaceMaxRetries=%d, segmentPromptChars=%d, segmentResponseChars=%d, strictFixedBatchMode=%b, fixedBatchSize=%d, progressEnabled=%b, progressPollMs=%d, reduceInitialChunkSize=%d, reduceMinChunkSize=%d, reduceMaxLevels=%d, reduceChunkSummaryMaxChars=%d, finalReduceMaxSummaries=%d, finalReduceSummaryMaxChars=%d, finalReduceMaxAttempts=%d}";

    private static final Map<String, String> ENV = new ProcessBuilder().environment();

    // Defaults
    private static final int D_SINGLE_PASS_MAX_SELECTED = 200;
    private static final int D_BATCH_SIZE = 50;
    private static final int D_MAX_PARALLEL = 3;

    private static final int D_SINGLE_PASS_MESSAGE_MAX_CHARS = 60000;
    private static final int D_SINGLE_PASS_CONTEXT_MAX_CHARS = 52000;

    private static final int D_MAP_MESSAGE_MAX_CHARS = 45000;
    private static final int D_MAP_CONTEXT_MAX_CHARS = 38000;

    private static final int D_REDUCE_MESSAGE_MAX_CHARS = 55000;
    private static final int D_REDUCE_CONTEXT_MAX_CHARS = 48000;

    private static final int D_RETRY_CONTEXT_CHARS = 18000;
    private static final int D_RETRY_MESSAGE_MAX_CHARS = 24000;

    private static final int D_WORKSPACE_TIMEOUT_SECONDS = 90;
    private static final int D_WORKSPACE_MAX_RETRIES = 1;

    // strict/exhaustive controls
    private static final boolean D_EXHAUSTIVE_MODE = true;
    private static final int D_MIN_BATCH_SIZE = 1;
    private static final int D_MAX_COVERAGE_PASSES = 3;
    private static final boolean D_REBATCH_ON_CONTEXT_LIMIT = true;
    private static final boolean D_RETRY_REDUCE_ON_CONTEXT_LIMIT = true;

    // segmentation controls
    private static final int D_SEGMENT_PROMPT_CHARS = 3500;
    private static final int D_SEGMENT_RESPONSE_CHARS = 5000;

    // strict fixed-window map mode controls
    private static final boolean D_STRICT_FIXED_BATCH_MODE = true;
    private static final int D_FIXED_BATCH_SIZE = 5;

    // UI progress hints
    private static final boolean D_PROGRESS_ENABLED = true;
    private static final int D_PROGRESS_POLL_MS = 1200;

    // New hierarchical reduce performance/safety controls
    private static final int D_REDUCE_INITIAL_CHUNK_SIZE = 6;
    private static final int D_REDUCE_MIN_CHUNK_SIZE = 2;
    private static final int D_REDUCE_MAX_LEVELS = 3;
    private static final int D_REDUCE_CHUNK_SUMMARY_MAX_CHARS = 900;

    private static final int D_FINAL_REDUCE_MAX_SUMMARIES = 3;
    private static final int D_FINAL_REDUCE_SUMMARY_MAX_CHARS = 900;
    private static final int D_FINAL_REDUCE_MAX_ATTEMPTS = 2;

    // Loaded values
    private final int singlePassMaxSelected;
    private final int batchSize;
    private final int minBatchSize;
    private final int maxParallel;
    private final int maxCoveragePasses;

    private final boolean exhaustiveMode;
    private final boolean rebatchOnContextLimit;
    private final boolean retryReduceOnContextLimit;

    private final int singlePassMessageMaxChars;
    private final int singlePassContextMaxChars;

    private final int mapMessageMaxChars;
    private final int mapContextMaxChars;

    private final int reduceMessageMaxChars;
    private final int reduceContextMaxChars;

    private final int retryContextChars;
    private final int retryMessageMaxChars;

    private final Duration workspaceTimeout;
    private final int workspaceMaxRetries;

    private final int segmentPromptChars;
    private final int segmentResponseChars;

    private final boolean strictFixedBatchMode;
    private final int fixedBatchSize;

    private final boolean progressEnabled;
    private final int progressPollMs;

    // New
    private final int reduceInitialChunkSize;
    private final int reduceMinChunkSize;
    private final int reduceMaxLevels;
    private final int reduceChunkSummaryMaxChars;

    private final int finalReduceMaxSummaries;
    private final int finalReduceSummaryMaxChars;
    private final int finalReduceMaxAttempts;

    private MapReduceConfig(
            int singlePassMaxSelected,
            int batchSize,
            int minBatchSize,
            int maxParallel,
            int maxCoveragePasses,
            boolean exhaustiveMode,
            boolean rebatchOnContextLimit,
            boolean retryReduceOnContextLimit,
            int singlePassMessageMaxChars,
            int singlePassContextMaxChars,
            int mapMessageMaxChars,
            int mapContextMaxChars,
            int reduceMessageMaxChars,
            int reduceContextMaxChars,
            int retryContextChars,
            int retryMessageMaxChars,
            Duration workspaceTimeout,
            int workspaceMaxRetries,
            int segmentPromptChars,
            int segmentResponseChars,
            boolean strictFixedBatchMode,
            int fixedBatchSize,
            boolean progressEnabled,
            int progressPollMs,
            int reduceInitialChunkSize,
            int reduceMinChunkSize,
            int reduceMaxLevels,
            int reduceChunkSummaryMaxChars,
            int finalReduceMaxSummaries,
            int finalReduceSummaryMaxChars,
            int finalReduceMaxAttempts
    ) {
        this.singlePassMaxSelected = singlePassMaxSelected;
        this.batchSize = batchSize;
        this.minBatchSize = minBatchSize;
        this.maxParallel = maxParallel;
        this.maxCoveragePasses = maxCoveragePasses;

        this.exhaustiveMode = exhaustiveMode;
        this.rebatchOnContextLimit = rebatchOnContextLimit;
        this.retryReduceOnContextLimit = retryReduceOnContextLimit;

        this.singlePassMessageMaxChars = singlePassMessageMaxChars;
        this.singlePassContextMaxChars = singlePassContextMaxChars;
        this.mapMessageMaxChars = mapMessageMaxChars;
        this.mapContextMaxChars = mapContextMaxChars;
        this.reduceMessageMaxChars = reduceMessageMaxChars;
        this.reduceContextMaxChars = reduceContextMaxChars;
        this.retryContextChars = retryContextChars;
        this.retryMessageMaxChars = retryMessageMaxChars;

        this.workspaceTimeout = workspaceTimeout;
        this.workspaceMaxRetries = workspaceMaxRetries;

        this.segmentPromptChars = segmentPromptChars;
        this.segmentResponseChars = segmentResponseChars;

        this.strictFixedBatchMode = strictFixedBatchMode;
        this.fixedBatchSize = fixedBatchSize;

        this.progressEnabled = progressEnabled;
        this.progressPollMs = progressPollMs;

        this.reduceInitialChunkSize = reduceInitialChunkSize;
        this.reduceMinChunkSize = reduceMinChunkSize;
        this.reduceMaxLevels = reduceMaxLevels;
        this.reduceChunkSummaryMaxChars = reduceChunkSummaryMaxChars;

        this.finalReduceMaxSummaries = finalReduceMaxSummaries;
        this.finalReduceSummaryMaxChars = finalReduceSummaryMaxChars;
        this.finalReduceMaxAttempts = finalReduceMaxAttempts;
    }

    public static MapReduceConfig load() {
        int singlePassMaxSelected = boundedInt(ENV_REVIEW_MR_SINGLE_PASS_MAX_SELECTED, D_SINGLE_PASS_MAX_SELECTED, 1, 20000);
        int batchSize = boundedInt(ENV_REVIEW_MR_BATCH_SIZE, D_BATCH_SIZE, 1, 500);
        int minBatchSize = boundedInt(ENV_REVIEW_MR_MIN_BATCH_SIZE, D_MIN_BATCH_SIZE, 1, 128);
        int maxParallel = boundedInt(ENV_REVIEW_MR_MAX_PARALLEL, D_MAX_PARALLEL, 1, 16);
        int maxCoveragePasses = boundedInt(ENV_REVIEW_MR_MAX_COVERAGE_PASSES, D_MAX_COVERAGE_PASSES, 1, 20);

        boolean exhaustiveMode = booleanFromEnv(ENV_REVIEW_MR_EXHAUSTIVE_MODE, D_EXHAUSTIVE_MODE);
        boolean rebatchOnContextLimit = booleanFromEnv(ENV_REVIEW_MR_REBATCH_ON_CONTEXT_LIMIT, D_REBATCH_ON_CONTEXT_LIMIT);
        boolean retryReduceOnContextLimit = booleanFromEnv(ENV_REVIEW_MR_RETRY_REDUCE_ON_CONTEXT_LIMIT, D_RETRY_REDUCE_ON_CONTEXT_LIMIT);

        int singlePassMessageMaxChars = boundedInt(ENV_REVIEW_MR_SINGLE_PASS_MESSAGE_MAX_CHARS, D_SINGLE_PASS_MESSAGE_MAX_CHARS, 1000, 500000);
        int singlePassContextMaxChars = boundedInt(ENV_REVIEW_MR_SINGLE_PASS_CONTEXT_MAX_CHARS, D_SINGLE_PASS_CONTEXT_MAX_CHARS, 1000, 500000);

        int mapMessageMaxChars = boundedInt(ENV_REVIEW_MR_MAP_MESSAGE_MAX_CHARS, D_MAP_MESSAGE_MAX_CHARS, 1000, 500000);
        int mapContextMaxChars = boundedInt(ENV_REVIEW_MR_MAP_CONTEXT_MAX_CHARS, D_MAP_CONTEXT_MAX_CHARS, 1000, 500000);

        int reduceMessageMaxChars = boundedInt(ENV_REVIEW_MR_REDUCE_MESSAGE_MAX_CHARS, D_REDUCE_MESSAGE_MAX_CHARS, 1000, 500000);
        int reduceContextMaxChars = boundedInt(ENV_REVIEW_MR_REDUCE_CONTEXT_MAX_CHARS, D_REDUCE_CONTEXT_MAX_CHARS, 1000, 500000);

        int retryContextChars = boundedInt(ENV_REVIEW_MR_RETRY_CONTEXT_CHARS, D_RETRY_CONTEXT_CHARS, 500, 500000);
        int retryMessageMaxChars = boundedInt(ENV_REVIEW_MR_RETRY_MESSAGE_MAX_CHARS, D_RETRY_MESSAGE_MAX_CHARS, 500, 500000);

        int timeoutSec = boundedInt(ENV_REVIEW_MR_WORKSPACE_TIMEOUT_SECONDS, D_WORKSPACE_TIMEOUT_SECONDS, 5, 600);
        int maxRetries = boundedInt(ENV_REVIEW_MR_WORKSPACE_MAX_RETRIES, D_WORKSPACE_MAX_RETRIES, 0, 10);

        int segmentPromptChars = boundedInt(ENV_REVIEW_MR_SEGMENT_PROMPT_CHARS, D_SEGMENT_PROMPT_CHARS, 200, 200000);
        int segmentResponseChars = boundedInt(ENV_REVIEW_MR_SEGMENT_RESPONSE_CHARS, D_SEGMENT_RESPONSE_CHARS, 200, 200000);

        boolean strictFixedBatchMode = booleanFromEnv(ENV_REVIEW_MR_STRICT_FIXED_BATCH_MODE, D_STRICT_FIXED_BATCH_MODE);
        int fixedBatchSize = boundedInt(ENV_REVIEW_MR_FIXED_BATCH_SIZE, D_FIXED_BATCH_SIZE, 1, 128);

        boolean progressEnabled = booleanFromEnv(ENV_REVIEW_MR_PROGRESS_ENABLED, D_PROGRESS_ENABLED);
        int progressPollMs = boundedInt(ENV_REVIEW_MR_PROGRESS_POLL_MS, D_PROGRESS_POLL_MS, 250, 15000);

        int reduceInitialChunkSize = boundedInt(ENV_REVIEW_MR_REDUCE_INITIAL_CHUNK_SIZE, D_REDUCE_INITIAL_CHUNK_SIZE, 2, 64);
        int reduceMinChunkSize = boundedInt(ENV_REVIEW_MR_REDUCE_MIN_CHUNK_SIZE, D_REDUCE_MIN_CHUNK_SIZE, 1, 64);
        int reduceMaxLevels = boundedInt(ENV_REVIEW_MR_REDUCE_MAX_LEVELS, D_REDUCE_MAX_LEVELS, 1, 20);
        int reduceChunkSummaryMaxChars = boundedInt(ENV_REVIEW_MR_REDUCE_CHUNK_SUMMARY_MAX_CHARS, D_REDUCE_CHUNK_SUMMARY_MAX_CHARS, 200, 20000);

        int finalReduceMaxSummaries = boundedInt(ENV_REVIEW_MR_FINAL_REDUCE_MAX_SUMMARIES, D_FINAL_REDUCE_MAX_SUMMARIES, 1, 20);
        int finalReduceSummaryMaxChars = boundedInt(ENV_REVIEW_MR_FINAL_REDUCE_SUMMARY_MAX_CHARS, D_FINAL_REDUCE_SUMMARY_MAX_CHARS, 200, 20000);
        int finalReduceMaxAttempts = boundedInt(ENV_REVIEW_MR_FINAL_REDUCE_MAX_ATTEMPTS, D_FINAL_REDUCE_MAX_ATTEMPTS, 1, 20);

        // Safety normalization
        if (singlePassContextMaxChars > singlePassMessageMaxChars) {
            singlePassContextMaxChars = singlePassMessageMaxChars;
        }
        if (mapContextMaxChars > mapMessageMaxChars) {
            mapContextMaxChars = mapMessageMaxChars;
        }
        if (reduceContextMaxChars > reduceMessageMaxChars) {
            reduceContextMaxChars = reduceMessageMaxChars;
        }
        if (retryContextChars > retryMessageMaxChars) {
            retryContextChars = retryMessageMaxChars;
        }

        if (minBatchSize > batchSize) {
            minBatchSize = batchSize;
        }

        if (strictFixedBatchMode) {
            batchSize = Math.max(minBatchSize, fixedBatchSize);
        }

        if (reduceMinChunkSize > reduceInitialChunkSize) {
            reduceMinChunkSize = reduceInitialChunkSize;
        }

        return new MapReduceConfig(
                singlePassMaxSelected,
                batchSize,
                minBatchSize,
                maxParallel,
                maxCoveragePasses,
                exhaustiveMode,
                rebatchOnContextLimit,
                retryReduceOnContextLimit,
                singlePassMessageMaxChars,
                singlePassContextMaxChars,
                mapMessageMaxChars,
                mapContextMaxChars,
                reduceMessageMaxChars,
                reduceContextMaxChars,
                retryContextChars,
                retryMessageMaxChars,
                Duration.ofSeconds(timeoutSec),
                maxRetries,
                segmentPromptChars,
                segmentResponseChars,
                strictFixedBatchMode,
                fixedBatchSize,
                progressEnabled,
                progressPollMs,
                reduceInitialChunkSize,
                reduceMinChunkSize,
                reduceMaxLevels,
                reduceChunkSummaryMaxChars,
                finalReduceMaxSummaries,
                finalReduceSummaryMaxChars,
                finalReduceMaxAttempts
        );
    }

    private static int boundedInt(String key, int defaultValue, int min, int max) {
        int v = parseIntFromEnv(key, defaultValue);
        if (v < min) {
            return min;
        }
        if (v > max) {
            return max;
        }
        return v;
    }

    private static boolean booleanFromEnv(String key, boolean defaultValue) {
        String v = valueFromEnv(key);
        if (v == null || v.isBlank()) {
            return defaultValue;
        }

        String n = v.trim().toLowerCase(Locale.ROOT);
        if (VALUE_ONE.equals(n) || VALUE_TRUE.equals(n) || VALUE_YES.equals(n) || VALUE_Y.equals(n) || VALUE_ON.equals(n)) {
            return true;
        }
        if (VALUE_ZERO.equals(n) || VALUE_FALSE.equals(n) || VALUE_NO.equals(n) || VALUE_N.equals(n) || VALUE_OFF.equals(n)) {
            return false;
        }
        return defaultValue;
    }

    private static int parseIntFromEnv(String key, int defaultValue) {
        String v = valueFromEnv(key);
        if (v == null || v.isBlank()) {
            return defaultValue;
        }
        return parseIntOrDefault(v, defaultValue);
    }

    private static String valueFromEnv(String key) {
        String env = ENV.get(key);
        if (env != null && !env.isBlank()) {
            return env;
        }
        return null;
    }

    private static int parseIntOrDefault(String s, int defaultValue) {
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException ignored) {
            log.log(Level.FINE, LOG_INVALID_INT_ENV, s);
            return defaultValue;
        }
    }

    public int getSinglePassMaxSelected() {
        return singlePassMaxSelected;
    }

    public int getBatchSize() {
        return batchSize;
    }

    public int getMinBatchSize() {
        return minBatchSize;
    }

    public int getMaxParallel() {
        return maxParallel;
    }

    public int getMaxCoveragePasses() {
        return maxCoveragePasses;
    }

    public boolean isExhaustiveMode() {
        return exhaustiveMode;
    }

    boolean isRebatchOnContextLimit() {
        return rebatchOnContextLimit;
    }

    boolean isRetryReduceOnContextLimit() {
        return retryReduceOnContextLimit;
    }

    public int getSinglePassMessageMaxChars() {
        return singlePassMessageMaxChars;
    }

    public int getSinglePassContextMaxChars() {
        return singlePassContextMaxChars;
    }

    public int getMapMessageMaxChars() {
        return mapMessageMaxChars;
    }

    public int getMapContextMaxChars() {
        return mapContextMaxChars;
    }

    public int getReduceMessageMaxChars() {
        return reduceMessageMaxChars;
    }

    public int getReduceContextMaxChars() {
        return reduceContextMaxChars;
    }

    public int getRetryContextChars() {
        return retryContextChars;
    }

    public int getRetryMessageMaxChars() {
        return retryMessageMaxChars;
    }

    public Duration getWorkspaceTimeout() {
        return workspaceTimeout;
    }

    public int getWorkspaceMaxRetries() {
        return workspaceMaxRetries;
    }

    public int getSegmentPromptChars() {
        return segmentPromptChars;
    }

    public int getSegmentResponseChars() {
        return segmentResponseChars;
    }

    public boolean isStrictFixedBatchMode() {
        return strictFixedBatchMode;
    }

    public int getFixedBatchSize() {
        return fixedBatchSize;
    }

    boolean isProgressEnabled() {
        return progressEnabled;
    }

    int getProgressPollMs() {
        return progressPollMs;
    }

    public int getReduceInitialChunkSize() {
        return reduceInitialChunkSize;
    }

    public int getReduceMinChunkSize() {
        return reduceMinChunkSize;
    }

    public int getReduceMaxLevels() {
        return reduceMaxLevels;
    }

    public int getReduceChunkSummaryMaxChars() {
        return reduceChunkSummaryMaxChars;
    }

    public int getFinalReduceMaxSummaries() {
        return finalReduceMaxSummaries;
    }

    public int getFinalReduceSummaryMaxChars() {
        return finalReduceSummaryMaxChars;
    }

    public int getFinalReduceMaxAttempts() {
        return finalReduceMaxAttempts;
    }

    @Override
    public String toString() {
        return String.format(
            Locale.ROOT,
            TOSTRING_TEMPLATE,
            Integer.valueOf(singlePassMaxSelected),
            Integer.valueOf(batchSize),
            Integer.valueOf(minBatchSize),
            Integer.valueOf(maxParallel),
            Integer.valueOf(maxCoveragePasses),
            Boolean.valueOf(exhaustiveMode),
            Boolean.valueOf(rebatchOnContextLimit),
            Boolean.valueOf(retryReduceOnContextLimit),
            Integer.valueOf(singlePassMessageMaxChars),
            Integer.valueOf(singlePassContextMaxChars),
            Integer.valueOf(mapMessageMaxChars),
            Integer.valueOf(mapContextMaxChars),
            Integer.valueOf(reduceMessageMaxChars),
            Integer.valueOf(reduceContextMaxChars),
            Integer.valueOf(retryContextChars),
            Integer.valueOf(retryMessageMaxChars),
            workspaceTimeout,
            Integer.valueOf(workspaceMaxRetries),
            Integer.valueOf(segmentPromptChars),
            Integer.valueOf(segmentResponseChars),
            Boolean.valueOf(strictFixedBatchMode),
            Integer.valueOf(fixedBatchSize),
            Boolean.valueOf(progressEnabled),
            Integer.valueOf(progressPollMs),
            Integer.valueOf(reduceInitialChunkSize),
            Integer.valueOf(reduceMinChunkSize),
            Integer.valueOf(reduceMaxLevels),
            Integer.valueOf(reduceChunkSummaryMaxChars),
            Integer.valueOf(finalReduceMaxSummaries),
            Integer.valueOf(finalReduceSummaryMaxChars),
            Integer.valueOf(finalReduceMaxAttempts)
        );
    }
}
