package com.roadtrip.corridor;

import static com.roadtrip.corridor.TripData.*;

/**
 * Where Sim mode is driving when it leaves the main route: along a stop's exit route, parked at the stop,
 * and back along its return route. The position on the main route itself stays with the caller.
 */
final class SimDrive {
    enum Leg { MAIN, INBOUND, OUTBOUND }

    /** How long before an exit Sim mode offers to take it. */
    static final double EXIT_WINDOW_SECONDS = 30;

    Leg leg = Leg.MAIN;
    double legMeters;
    /** The stop whose exit the driver chose to take, or is visiting. */
    Stop detour;
    /** The stop most recently offered, so each approach asks once. */
    Stop offered;

    void reset() {
        leg = Leg.MAIN;
        legMeters = 0;
        detour = null;
        offered = null;
    }

    boolean exitTaken() {
        return detour != null;
    }

    /** Seconds until the main-route position reaches the stop's exit at the given speed. */
    static double secondsToExit(Stop stop, double mainMeters, double metersPerSecond) {
        if (metersPerSecond <= 0) return Double.POSITIVE_INFINITY;
        return (stop.fork - mainMeters) / metersPerSecond;
    }

    /** Whether to offer the selected stop's exit now: on the main route, within the window, not yet asked. */
    boolean shouldOfferExit(Stop selected, TripEngine.Phase phase, double mainMeters, double metersPerSecond) {
        if (selected == null || phase != TripEngine.Phase.MAIN || leg != Leg.MAIN || exitTaken()
                || selected == offered) return false;
        double seconds = secondsToExit(selected, mainMeters, metersPerSecond);
        return seconds >= 0 && seconds <= EXIT_WINDOW_SECONDS;
    }

    /** Whether the offer for this stop still makes sense, so an open pop-up can close once the exit is passed. */
    boolean exitStillAhead(Stop stop, double mainMeters) {
        return leg == Leg.MAIN && stop.fork >= mainMeters;
    }

    void takeExit(Stop stop) {
        detour = stop;
        offered = stop;
    }

    /** Parked at the stop, waiting for Resume drive. */
    boolean parked() {
        return leg == Leg.INBOUND && legMeters >= detour.inbound.length();
    }

    /** Map label for the Sim marker: Sim, then Nav while navigating to a stop, then the detour leg. */
    String label(Stop selected) {
        if (selected == null && leg == Leg.MAIN) return "Sim";
        if (parked()) return "Sim - Nav - Stop";
        return switch (leg) {
            case INBOUND -> "Sim - Nav - Exit";
            case OUTBOUND -> "Sim - Nav - Return";
            case MAIN -> exitTaken() ? "Sim - Nav - Exit" : "Sim - Nav";
        };
    }

    Route route(TripData data) {
        return switch (leg) {
            case MAIN -> data.main;
            case INBOUND -> detour.inbound;
            case OUTBOUND -> detour.outbound;
        };
    }

    double along(double mainMeters) {
        return leg == Leg.MAIN ? mainMeters : legMeters;
    }

    /**
     * Drives {@code meters} further and returns the new main-route position. Follows the chosen exit, parks at
     * the stop, leaves it once the engine has resumed the drive, and rejoins the main route after the return leg.
     */
    double advance(TripData data, double mainMeters, double meters, Stop selected, TripEngine.Phase phase) {
        double length = data.main.length();
        switch (leg) {
            case MAIN -> {
                if (exitTaken() && selected != detour) detour = null;
                if (exitTaken() && mainMeters <= detour.fork && mainMeters + meters >= detour.fork) {
                    leg = Leg.INBOUND;
                    legMeters = Math.min(detour.inbound.length(), mainMeters + meters - detour.fork);
                    return detour.fork;
                }
                if (exitTaken() && mainMeters > detour.fork) detour = null;
                return Math.min(length, mainMeters + meters);
            }
            case INBOUND -> {
                if (selected != detour) return rejoin(length, 0);
                if (phase == TripEngine.Phase.RETURN) {
                    leg = Leg.OUTBOUND;
                    legMeters = 0;
                    return mainMeters;
                }
                legMeters = Math.min(detour.inbound.length(), legMeters + meters);
                return mainMeters;
            }
            case OUTBOUND -> {
                legMeters += meters;
                if (legMeters < detour.outbound.length()) return mainMeters;
                return rejoin(length, legMeters - detour.outbound.length());
            }
        }
        return mainMeters;
    }

    private double rejoin(double length, double carry) {
        double at = Math.min(length, detour.rejoin + carry);
        leg = Leg.MAIN;
        legMeters = 0;
        detour = null;
        return at;
    }
}
