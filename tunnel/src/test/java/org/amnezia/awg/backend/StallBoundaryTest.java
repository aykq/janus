/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.backend;

import static org.junit.Assert.assertEquals;

import org.amnezia.awg.backend.StallDetector.Verdict;
import org.junit.Test;

public class StallBoundaryTest {
    @Test
    public void exactlyTheMinimumUnansweredTrafficAfterTheTimeoutIsAStall() {
        final StallDetector d = new StallDetector(20_000, 600);
        d.onSample(0, 92, 148);
        assertEquals(Verdict.IDLE, d.onSample(20_000, 92, 747));
        assertEquals(Verdict.STALLED, d.onSample(20_000, 92, 748));
    }

    @Test
    public void trafficAnsweredEarlierDoesNotCountTowardsAStall() {
        final StallDetector d = new StallDetector(20_000, 600);
        d.onSample(0, 92, 148);
        d.onSample(2_000, 500, 90_000);
        assertEquals(Verdict.IDLE, d.onSample(30_000, 500, 90_100));
    }
}
