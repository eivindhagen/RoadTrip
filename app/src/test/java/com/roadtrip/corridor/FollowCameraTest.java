package com.roadtrip.corridor;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.Random;

import org.junit.Test;

/** Checks the Recenter follow mode's framing rules without drawing anything. */
public class FollowCameraTest {
    private static final int WIDTH = 1080, HEIGHT = 1500;
    private static final float PADDING = 26;

    @Test
    public void positionSitsInTheBottomThirdInsideTheBorder() {
        assertTrue(CorridorMap.FOLLOW_ANCHOR >= 2f / 3);
        assertTrue(CorridorMap.FOLLOW_ANCHOR <= 1 - CorridorMap.FOLLOW_BORDER);
        assertEquals(0.10f, CorridorMap.FOLLOW_BORDER, 1e-6);
    }

    @Test
    public void keepsTheDefaultZoomWhenTheStopAlreadyFits() {
        float scale = 0.05f;
        assertEquals(scale, CorridorMap.followScale(scale, 100, 500, WIDTH, HEIGHT, PADDING), 1e-9);
    }

    @Test
    public void nextStopAlwaysLandsInsideTheBorder() {
        Random random = new Random(7);
        float base = (float) (HEIGHT * 0.79 / 12500);
        double minX = WIDTH * CorridorMap.FOLLOW_BORDER, maxX = WIDTH - minX;
        double minY = HEIGHT * CorridorMap.FOLLOW_BORDER, maxY = HEIGHT - minY;
        for (int i = 0; i < 10_000; i++) {
            double east = (random.nextDouble() * 2 - 1) * 200_000;
            double north = (random.nextDouble() * 2 - 1) * 200_000;
            float scale = CorridorMap.followScale(base, east, north, WIDTH, HEIGHT, PADDING);
            assertTrue(scale <= base);
            double x = WIDTH * 0.5 + east * scale;
            double y = HEIGHT * CorridorMap.FOLLOW_ANCHOR - north * scale;
            String at = "stop at " + Math.round(east) + " E, " + Math.round(north) + " N";
            assertTrue(at, x >= minX + PADDING - 0.5 && x <= maxX - PADDING + 0.5);
            assertTrue(at, y >= minY + PADDING - 0.5 && y <= maxY - PADDING + 0.5);
        }
    }

    @Test
    public void positionIsInsideTheBorder() {
        double y = HEIGHT * CorridorMap.FOLLOW_ANCHOR;
        assertTrue(y > HEIGHT * 2 / 3.0);
        assertTrue(y < HEIGHT * (1 - CorridorMap.FOLLOW_BORDER));
    }
}
