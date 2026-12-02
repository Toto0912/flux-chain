package com.admin.common.utils;

import org.junit.jupiter.api.Test;
import java.util.Arrays;
import java.util.Collections;
import static org.junit.jupiter.api.Assertions.*;

class ForwardChainSelectionTest {
    @Test void usesBestPathWhenItBeatsCurrentByMoreThanThreshold() {
        assertEquals(1, ForwardChainSelection.choosePath(Arrays.asList(50d, 40d), Arrays.asList(true, true), 0, 5));
    }
    @Test void keepsCurrentPathWhenImprovementDoesNotExceedThreshold() {
        assertEquals(0, ForwardChainSelection.choosePath(Arrays.asList(50d, 45d), Arrays.asList(true, true), 0, 5));
    }
    @Test void immediatelyLeavesFailedCurrentPathWhenAnotherIsAvailable() {
        assertEquals(1, ForwardChainSelection.choosePath(Arrays.asList(null, 900d), Arrays.asList(false, true), 0, 1000));
    }
    @Test void keepsLastChoiceWhenEveryPathIsUnavailable() {
        assertEquals(1, ForwardChainSelection.choosePath(Arrays.asList(null, null), Arrays.asList(false, false), 1, 1));
    }
    @Test void greaterCoverageWinsEvenWithAHighLatencyPenalty() {
        var rows = Arrays.asList(Arrays.asList(2d, null), Arrays.asList(35d, 40d));
        assertEquals(1, ForwardChainSelection.chooseByCoverage(rows, 0, 1000));
    }

    @Test void comparesOnlyIdenticalDestinationsAndUsesStrictThreshold() {
        var rows = Arrays.asList(Arrays.asList(35d, 1d, null), Arrays.asList(20d, null, 500d));
        assertEquals(1, ForwardChainSelection.chooseByCoverage(rows, 0, 14));
        assertEquals(0, ForwardChainSelection.chooseByCoverage(rows, 0, 15));
    }

    @Test void comparesMeanAcrossSharedTargets() {
        var rows = Arrays.asList(Arrays.asList(10d, 90d), Arrays.asList(20d, 50d));
        assertEquals(1, ForwardChainSelection.chooseByCoverage(rows, 0, 14));
        assertEquals(0, ForwardChainSelection.chooseByCoverage(rows, 0, 15));
    }

    @Test void disjointSamplesOrTotalFailureKeepCurrentPath() {
        assertEquals(1, ForwardChainSelection.chooseByCoverage(
                Arrays.asList(Arrays.asList(1d, null), Arrays.asList(null, 500d)), 1, 1));
        assertEquals(1, ForwardChainSelection.chooseByCoverage(
                Arrays.asList(Collections.singletonList(null), Collections.singletonList(null)), 1, 1));
    }

    @Test void countsCartesianRouteCombinationsWithoutA125PathLimit() {
        assertEquals(125, ForwardChainSelection.countCombinations(Arrays.asList(5, 5, 5)));
        assertEquals(1024, ForwardChainSelection.countCombinations(Arrays.asList(4, 4, 4, 4, 4)));
        assertEquals(0, ForwardChainSelection.countCombinations(Collections.singletonList(0)));
    }
}
