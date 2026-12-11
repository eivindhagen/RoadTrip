package com.roadtrip.corridor;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import org.junit.Before;
import org.junit.Test;

import static com.roadtrip.corridor.TripData.*;
import static com.roadtrip.corridor.TripEngine.Phase;

public class SimDriveTest {
    private static final double SPEED = 60 * 1609.344 / 3600; // 60 mph in m/s

    private TripData data;
    private Stop stop;
    private SimDrive sim;

    @Before
    public void setUp() throws Exception {
        data = TripPacks.load(false, false);
        stop = data.stops.stream().filter(s -> s.required).findFirst().get();
        sim = new SimDrive();
    }

    @Test
    public void offersTheExitOnlyInTheLast30Seconds() {
        assertFalse(sim.shouldOfferExit(stop, Phase.MAIN, stop.fork - 31 * SPEED, SPEED));
        assertTrue(sim.shouldOfferExit(stop, Phase.MAIN, stop.fork - 29 * SPEED, SPEED));
        assertTrue(sim.shouldOfferExit(stop, Phase.MAIN, stop.fork, SPEED));
        assertFalse(sim.shouldOfferExit(stop, Phase.MAIN, stop.fork + 1, SPEED));
    }

    @Test
    public void doesNotOfferWithoutAStopOrWhenStoppedOrAlreadyAsked() {
        double near = stop.fork - 10 * SPEED;
        assertFalse(sim.shouldOfferExit(null, Phase.MAIN, near, SPEED));
        assertFalse(sim.shouldOfferExit(stop, Phase.MAIN, near, 0));
        assertFalse(sim.shouldOfferExit(stop, Phase.TO_STOP, near, SPEED));
        sim.offered = stop;
        assertFalse(sim.shouldOfferExit(stop, Phase.MAIN, near, SPEED));
        sim.reset();
        assertTrue(sim.shouldOfferExit(stop, Phase.MAIN, near, SPEED));
    }

    @Test
    public void staysOnTheMainRouteUnlessTheExitIsTaken() {
        double at = sim.advance(data, stop.fork - 10, 50, stop, Phase.MAIN);
        assertEquals(stop.fork + 40, at, 1e-6);
        assertEquals(SimDrive.Leg.MAIN, sim.leg);
    }

    @Test
    public void takesTheExitAtTheForkAndCarriesTheRemainder() {
        sim.takeExit(stop);
        double at = sim.advance(data, stop.fork - 100, 50, stop, Phase.MAIN);
        assertEquals(stop.fork - 50, at, 1e-6);
        assertEquals(SimDrive.Leg.MAIN, sim.leg);
        at = sim.advance(data, at, 80, stop, Phase.MAIN);
        assertEquals(stop.fork, at, 1e-6);
        assertEquals(SimDrive.Leg.INBOUND, sim.leg);
        assertEquals(30, sim.legMeters, 1e-6);
        assertSame(stop.inbound, sim.route(data));
        assertEquals(30, sim.along(at), 1e-6);
    }

    @Test
    public void fullDetourParksThenReturnsToTheRejoinPoint() {
        sim.takeExit(stop);
        double at = sim.advance(data, stop.fork, 0, stop, Phase.MAIN);
        assertEquals(SimDrive.Leg.INBOUND, sim.leg);
        at = sim.advance(data, at, stop.inbound.length() + 500, stop, Phase.TO_STOP);
        assertTrue(sim.parked());
        assertEquals(stop.inbound.length(), sim.legMeters, 1e-6);

        // Parked until the driver taps Resume drive.
        at = sim.advance(data, at, 1000, stop, Phase.STOPPED);
        assertTrue(sim.parked());

        at = sim.advance(data, at, 0, stop, Phase.RETURN);
        assertEquals(SimDrive.Leg.OUTBOUND, sim.leg);
        assertSame(stop.outbound, sim.route(data));

        at = sim.advance(data, at, stop.outbound.length() + 25, stop, Phase.RETURN);
        assertEquals(SimDrive.Leg.MAIN, sim.leg);
        assertEquals(stop.rejoin + 25, at, 1e-6);
        assertNull(sim.detour);
        assertSame(data.main, sim.route(data));
    }

    @Test
    public void cancellingTheStopOnTheExitReturnsToTheRoute() {
        sim.takeExit(stop);
        double at = sim.advance(data, stop.fork, 10, stop, Phase.MAIN);
        assertEquals(SimDrive.Leg.INBOUND, sim.leg);
        at = sim.advance(data, at, 10, null, Phase.MAIN);
        assertEquals(SimDrive.Leg.MAIN, sim.leg);
        assertEquals(stop.rejoin, at, 1e-6);
    }

    @Test
    public void changingTheSelectedStopDropsTheTakenExit() {
        Stop other = data.stops.stream().filter(s -> s != stop).findFirst().get();
        sim.takeExit(stop);
        double at = sim.advance(data, stop.fork - 10, 50, other, Phase.MAIN);
        assertEquals(stop.fork + 40, at, 1e-6);
        assertEquals(SimDrive.Leg.MAIN, sim.leg);
        assertFalse(sim.exitTaken());
    }

    @Test
    public void openOfferClosesOnceTheExitIsPassed() {
        assertTrue(sim.exitStillAhead(stop, stop.fork - 1));
        assertFalse(sim.exitStillAhead(stop, stop.fork + 1));
    }

    @Test
    public void labelShowsNavigationAndDetourState() {
        assertEquals("Sim", sim.label(null));
        assertEquals("Sim - Nav", sim.label(stop));
        sim.takeExit(stop);
        assertEquals("Sim - Nav - Exit", sim.label(stop));
        double at = sim.advance(data, stop.fork, 10, stop, Phase.MAIN);
        assertEquals("Sim - Nav - Exit", sim.label(stop));
        at = sim.advance(data, at, stop.inbound.length(), stop, Phase.TO_STOP);
        assertEquals("Sim - Nav - Stop", sim.label(stop));
        sim.advance(data, at, 0, stop, Phase.RETURN);
        assertEquals("Sim - Nav - Return", sim.label(stop));
    }
}
