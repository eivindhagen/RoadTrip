package com.roadtrip.corridor;

import static org.junit.Assert.assertEquals;

import java.time.ZonedDateTime;

import org.junit.Test;

import static com.roadtrip.corridor.TripData.*;

public class HoursTest {
    // Friday, December 11, 2026.
    private static ZonedDateTime friday(int hour, int minute) {
        return ZonedDateTime.of(2026, 12, 11, hour, minute, 0, 0, WASHINGTON);
    }

    @Test
    public void missingServiceIsAbsent() {
        assertEquals(Open.ABSENT, new Hours("24h", "").at(friday(12, 0)));
    }

    @Test
    public void namedServiceWithoutHoursIsUnknown() {
        assertEquals(Open.UNKNOWN, new Hours("", "Cafe").at(friday(12, 0)));
    }

    @Test
    public void allDayIsAlwaysOpen() {
        assertEquals(Open.OPEN, new Hours("24h", "Rest area").at(friday(3, 0)));
    }

    @Test
    public void dailyRangeOpensAndCloses() {
        Hours store = new Hours("07:00-22:00", "Whole Foods Market");
        assertEquals(Open.CLOSED, store.at(friday(6, 59)));
        assertEquals(Open.OPEN, store.at(friday(7, 0)));
        assertEquals(Open.OPEN, store.at(friday(21, 59)));
        assertEquals(Open.CLOSED, store.at(friday(22, 0)));
    }

    @Test
    public void overnightRangeCarriesPastMidnight() {
        Hours diner = new Hours("18:00-02:00", "Diner");
        assertEquals(Open.OPEN, diner.at(friday(23, 30)));
        assertEquals(Open.OPEN, diner.at(friday(1, 30)));
        assertEquals(Open.CLOSED, diner.at(friday(2, 0)));
        assertEquals(Open.CLOSED, diner.at(friday(17, 0)));
    }

    @Test
    public void perDayHoursUseMondayFirstOrder() {
        // Mon..Sun; only Friday (index 4) is open.
        Hours shop = new Hours("||||09:00-17:00||", "Shop");
        assertEquals(Open.OPEN, shop.at(friday(10, 0)));
        assertEquals(Open.CLOSED, shop.at(friday(10, 0).plusDays(1)));
    }

    @Test
    public void multipleRangesInOneDay() {
        Hours split = new Hours("08:00-11:00,13:00-16:00", "Split");
        assertEquals(Open.OPEN, split.at(friday(9, 0)));
        assertEquals(Open.CLOSED, split.at(friday(12, 0)));
        assertEquals(Open.OPEN, split.at(friday(14, 0)));
    }
}
