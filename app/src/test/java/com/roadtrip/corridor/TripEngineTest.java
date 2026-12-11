package com.roadtrip.corridor;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.time.Instant;
import java.util.List;

import org.junit.Before;
import org.junit.Test;

import static com.roadtrip.corridor.TripData.*;
import static com.roadtrip.corridor.TripEngine.*;

/** Exercises the engine's route-based logic. No GPS fix is set, so nothing touches Android location APIs. */
public class TripEngineTest {
    // Friday, December 11, 2026 at 12:00 p.m. Washington time.
    private static final Instant NOON = Instant.parse("2026-12-11T20:00:00Z");

    private TripData data;
    private TripEngine engine;

    @Before
    public void setUp() throws Exception {
        data = TripPacks.load(false, false);
        engine = new TripEngine(data);
    }

    @Test
    public void findsTheRequiredStop() {
        assertNotNull(engine.requiredStop);
        assertTrue(engine.requiredStop.required);
    }

    @Test
    public void selectsTheRequiredStopBeforeReachingIt() {
        engine.progress = 0;
        engine.ensureRequiredStop();
        assertSame(engine.requiredStop, engine.selected);
    }

    @Test
    public void doesNotSelectTheRequiredStopAfterPassingIt() {
        engine.progress = engine.requiredStop.fork + 1;
        engine.ensureRequiredStop();
        assertNull(engine.selected);
    }

    @Test
    public void cancellingTheRequiredStopReselectsIt() {
        engine.ensureRequiredStop();
        engine.cancelStop();
        engine.ensureRequiredStop();
        assertSame(engine.requiredStop, engine.selected);
    }

    @Test
    public void skippingTheRequiredStopSticks() {
        engine.ensureRequiredStop();
        engine.skipRequiredStop();
        assertNull(engine.selected);
        assertTrue(engine.requiredSkipped);
        engine.ensureRequiredStop();
        assertNull(engine.selected);
    }

    @Test
    public void choosingTheRequiredStopAgainClearsTheSkip() {
        engine.skipRequiredStop();
        engine.select(engine.requiredStop);
        assertFalse(engine.requiredSkipped);
        engine.cancelStop();
        engine.ensureRequiredStop();
        assertSame(engine.requiredStop, engine.selected);
    }

    @Test
    public void skippingKeepsAnotherSelectedStop() {
        Stop other = data.stops.stream().filter(stop -> !stop.required).findFirst().get();
        engine.select(other);
        engine.skipRequiredStop();
        assertSame(other, engine.selected);
    }

    @Test
    public void requiredStopReturnsAfterAnEarlierDetour() {
        Stop earlier = data.stops.stream()
                .filter(stop -> !stop.required && stop.fork < engine.requiredStop.fork).findFirst().get();
        engine.select(earlier);
        engine.progress = earlier.rejoin;
        engine.cancelStop();
        engine.ensureRequiredStop();
        assertSame(engine.requiredStop, engine.selected);
    }

    @Test
    public void upcomingOnlyListsStopsAhead() {
        engine.progress = data.main.length() / 2;
        List<Option> options = engine.upcoming(NOON, Filter.RECOMMENDED);
        assertFalse(options.isEmpty());
        for (Option option : options) assertTrue(option.stop().fork >= engine.progress);
    }

    @Test
    public void upcomingSkipsTheSelectedStop() {
        engine.ensureRequiredStop();
        for (Option option : engine.upcoming(NOON, Filter.RECOMMENDED)) {
            assertFalse(option.stop() == engine.selected);
        }
    }

    @Test
    public void chargeFilterExcludesTeslaOnlySites() {
        assertTrue(data.stops.stream().anyMatch(stop -> stop.access.equals("tesla")));
        for (Option option : engine.upcoming(NOON, Filter.CHARGE)) {
            assertFalse(option.stop().access.equals("tesla"));
            assertTrue(option.compatible());
        }
    }

    @Test
    public void adapterSettingControlsNacsOnlySites() {
        Stop nacsOnly = data.stops.stream().filter(stop -> !stop.access.equals("tesla")
                && stop.connectors.containsKey("NACS") && !stop.connectors.containsKey("CCS")).findFirst().get();
        engine.adapter = true;
        assertTrue(engine.compatible(nacsOnly));
        engine.adapter = false;
        assertFalse(engine.compatible(nacsOnly));
        assertTrue(engine.compatible(engine.requiredStop));
    }

    @Test
    public void etasGrowAlongTheRoute() {
        List<Option> options = engine.upcoming(NOON, Filter.CHARGE);
        Option first = options.stream().min((a, b) -> Double.compare(a.stop().fork, b.stop().fork)).get();
        Option last = options.stream().max((a, b) -> Double.compare(a.stop().fork, b.stop().fork)).get();
        assertTrue(first.eta().isBefore(last.eta()));
        assertTrue(first.travelSeconds() >= 0);
        assertTrue(first.detourSeconds() >= 0);
    }

    @Test
    public void borderDelayOnlyAppliesToCrossBorderStops() {
        Stop canada = data.stops.stream().filter(stop -> stop.bc).findFirst().get();
        Stop washington = engine.requiredStop;
        long canadaBefore = engine.option(canada, NOON).travelSeconds();
        long washingtonBefore = engine.option(washington, NOON).travelSeconds();
        engine.borderDelay = 30;
        assertEquals(canadaBefore + 1800, engine.option(canada, NOON).travelSeconds());
        assertEquals(washingtonBefore, engine.option(washington, NOON).travelSeconds());
    }

    @Test
    public void borderDelayIsDroppedOnceAcrossTheBorder() {
        engine.progress = data.border + 1;
        Stop canada = data.stops.stream().filter(stop -> stop.bc && stop.fork > data.border + 1).findFirst().get();
        long before = engine.option(canada, NOON).travelSeconds();
        engine.borderDelay = 30;
        assertEquals(before, engine.option(canada, NOON).travelSeconds());
    }

    @Test
    public void timeFactorDefaultsToTheRouteModel() {
        assertEquals(1.0, engine.timeFactor(), 1e-9);
    }

    @Test
    public void simulationSpeedScalesTheTimeFactor() {
        double averageSpeed = data.main.length() / data.main.time();
        engine.simulationSpeed = averageSpeed;
        assertEquals(1.0, engine.timeFactor(), 1e-9);
        engine.simulationSpeed = averageSpeed * 2;
        assertEquals(0.5, engine.timeFactor(), 1e-9);
    }

    @Test
    public void nextCueLeadsToTheSelectedStopExit() {
        engine.progress = engine.requiredStop.fork - 500;
        engine.ensureRequiredStop();
        Cue cue = engine.nextCue();
        assertNotNull(cue);
        assertTrue(cue.distance() >= 0);
    }

    @Test
    public void resumeOnlyWorksWhenStopped() {
        engine.ensureRequiredStop();
        engine.resumeTrip();
        assertEquals(Phase.MAIN, engine.phase);
        engine.phase = Phase.STOPPED;
        engine.resumeTrip();
        assertEquals(Phase.RETURN, engine.phase);
    }
}
