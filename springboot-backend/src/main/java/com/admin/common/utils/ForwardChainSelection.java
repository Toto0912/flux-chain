package com.admin.common.utils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class ForwardChainSelection {
    private ForwardChainSelection() {}

    public static int choosePath(List<Double> latencyMs, List<Boolean> available, int currentIndex, double switchThresholdMs) {
        if (latencyMs == null || available == null || latencyMs.size() != available.size() || latencyMs.isEmpty()) return currentIndex;
        int best = -1;
        double bestLatency = Double.POSITIVE_INFINITY;
        for (int i = 0; i < latencyMs.size(); i++) {
            Double latency = latencyMs.get(i);
            if (Boolean.TRUE.equals(available.get(i)) && latency != null && Double.isFinite(latency) && latency < bestLatency) {
                best = i;
                bestLatency = latency;
            }
        }
        if (best < 0) return currentIndex;
        if (currentIndex < 0 || currentIndex >= latencyMs.size()) return best;
        if (currentIndex == best) return currentIndex;
        if (!Boolean.TRUE.equals(available.get(currentIndex)) || latencyMs.get(currentIndex) == null) return best;
        return latencyMs.get(currentIndex) - bestLatency > switchThresholdMs ? best : currentIndex;
    }

    /** Rows are paths. Columns are the same sampled targets in the same order; null means unreachable. */
    public static int chooseByCoverage(List<List<Double>> rows, int current, double threshold) {
        List<Integer> finalists = new ArrayList<>();
        int highest = 0;
        for (int i = 0; i < rows.size(); i++) {
            List<Double> row = rows.get(i);
            int count = row.size() - Collections.frequency(row, null);
            if (count > highest) {
                highest = count;
                finalists.clear();
            }
            if (count == highest && count > 0) finalists.add(i);
        }
        if (finalists.isEmpty()) return current;
        int incumbent = finalists.contains(current) ? current : finalists.get(0);
        if (finalists.size() == 1) return incumbent;

        // Use the same denominator and the same destinations for every tied path.
        double[] sums = new double[rows.size()];
        int common = 0;
        for (int column = 0; column < rows.get(incumbent).size(); column++) {
            final int target = column;
            if (finalists.stream().anyMatch(i -> rows.get(i).get(target) == null)) continue;
            common++;
            for (int i : finalists) sums[i] += rows.get(i).get(target);
        }
        if (common == 0) return incumbent;
        int best = incumbent;
        for (int i : finalists) {
            if (sums[i] < sums[best]) best = i;
        }
        if (incumbent != current) return best;
        return (sums[current] - sums[best]) / common > threshold ? best : current;
    }

    public static long countCombinations(List<Integer> candidateCounts) {
        if (candidateCounts == null || candidateCounts.isEmpty()) return 0;
        long total = 1;
        for (Integer count : candidateCounts) {
            if (count == null || count <= 0) return 0;
            total = Math.multiplyExact(total, count.longValue());
        }
        return total;
    }
}
