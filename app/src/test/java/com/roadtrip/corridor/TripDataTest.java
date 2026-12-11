package com.roadtrip.corridor;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import static com.roadtrip.corridor.TripData.*;

public class TripDataTest {
    private static final boolean[][] PACKS = {{false, false}, {false, true}, {true, false}, {true, true}};

    @Test
    public void everyPackIsConsistent() throws Exception {
        for (boolean[] pack : PACKS) {
            TripData data = TripPacks.load(pack[0], pack[1]);
            String label = TripData.packFile(pack[0], pack[1]);
            assertTrue(label, data.main.length() > 500_000);
            assertTrue(label, data.main.time() > 0);
            assertTrue(label + " border inside route", data.border > 0 && data.border < data.main.length());
            assertFalse(label, data.stops.isEmpty());
            double previous = -1;
            for (Stop stop : data.stops) {
                assertTrue(label + " " + stop.id + " forks before rejoining", stop.fork <= stop.rejoin);
                assertTrue(label + " " + stop.id + " is on the route", stop.rejoin <= data.main.length());
                assertTrue(label + " stops are sorted", stop.fork >= previous);
                assertTrue(label + " " + stop.id + " has detour routes",
                        stop.inbound.length() > 0 && stop.outbound.length() > 0);
                previous = stop.fork;
            }
        }
    }

    @Test
    public void everyPackHasExactlyOneRequiredWholeFoodsStop() throws Exception {
        for (boolean[] pack : PACKS) {
            TripData data = TripPacks.load(pack[0], pack[1]);
            long required = data.stops.stream().filter(stop -> stop.required).count();
            assertEquals(TripData.packFile(pack[0], pack[1]), 1, required);
            Stop stop = data.stops.stream().filter(s -> s.required).findFirst().get();
            assertTrue(stop.name.startsWith("Whole Foods Westlake"));
            assertTrue(stop.connectors.containsKey("CCS"));
            assertFalse("Seattle is in Washington", stop.bc);
        }
    }

    @Test
    public void britishColumbiaFlipsAtTheBorder() throws Exception {
        TripData north = TripPacks.load(false, false);
        assertFalse(north.inBritishColumbia(north.border - 1));
        assertTrue(north.inBritishColumbia(north.border + 1));
        TripData south = TripPacks.load(true, false);
        assertTrue(south.inBritishColumbia(south.border - 1));
        assertFalse(south.inBritishColumbia(south.border + 1));
    }

    @Test
    public void routeTimeIncreasesAlongTheRoute() throws Exception {
        Route route = TripPacks.load(false, false).main;
        assertEquals(0, route.timeAt(0), 1e-6);
        assertEquals(route.time(), route.timeAt(route.length()), 1e-6);
        double half = route.timeAt(route.length() / 2);
        assertTrue(half > 0 && half < route.time());
        assertTrue(route.timeAt(100_000) < route.timeAt(200_000));
    }

    @Test
    public void matchingAPointOnTheRouteFindsItsPosition() throws Exception {
        Route route = TripPacks.load(false, false).main;
        for (double at : new double[] {10_000, 250_000, 500_000}) {
            Point point = route.pointAt(at);
            Match match = route.match(point.lat(), point.lon(), Double.NaN, Double.NaN, 0, route.length() + 1);
            assertTrue("error at " + at, match.error() < 5);
            assertEquals(at, match.meters(), 50);
        }
    }
}
