package com.roadtrip.corridor;

import android.location.Location;
import android.os.SystemClock;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import static com.roadtrip.corridor.TripData.*;

final class TripEngine {
    enum Filter { RECOMMENDED, CHARGE, FOOD, RESTROOM }
    enum Phase { MAIN, TO_STOP, STOPPED, RETURN }
    record Reading(long uptime, double routeTime) {}
    record Option(Stop stop, double meters, long travelSeconds, long detourSeconds, Instant eta, Open charge, Open food, Open rest,
                  boolean compatible) {
        boolean directDistance() {
            return eta == null;
        }

        int servicesOpen() {
            return (charge == Open.OPEN ? 1 : 0) + (food == Open.OPEN ? 1 : 0) + (rest == Open.OPEN ? 1 : 0);
        }
    }
    record Cue(Step step, double distance, String section) {}

    final TripData data;
    final ArrayDeque<Reading> history = new ArrayDeque<>();
    Location fix;
    Match mainMatch, branchMatch;
    boolean onRoute, destinationReached;
    long missedUntil;
    double progress;
    long lastSample;
    Stop selected;
    final Stop requiredStop;
    boolean requiredSkipped;
    Phase phase = Phase.MAIN;
    int borderDelay;
    boolean adapter = true;
    double simulationSpeed;

    TripEngine(TripData data) {
        this.data = data;
        Stop required = null;
        for (Stop stop : data.stops) if (stop.required) required = stop;
        requiredStop = required;
    }

    boolean fresh() {
        return fix != null && SystemClock.elapsedRealtimeNanos() - fix.getElapsedRealtimeNanos() < 20_000_000_000L;
    }

    boolean isAwayFromRoute() {
        return fresh() && !onRoute;
    }

    void clearFix() {
        onRoute = false;
        fix = null;
        history.clear();
        lastSample = 0;
    }

    void accept(Location location) {
        if (!location.hasAccuracy() || location.getAccuracy() > 250
                || SystemClock.elapsedRealtimeNanos() - location.getElapsedRealtimeNanos() > 20_000_000_000L
                || (fix != null && fix.getElapsedRealtimeNanos() >= location.getElapsedRealtimeNanos())) return;
        if (location.getAccuracy() > 70 && fresh() && fix.getAccuracy() <= 70) return;
        boolean hadFix = fresh() && onRoute;
        fix = location;
        if (location.getAccuracy() > 70) {
            onRoute = false;
            return;
        }
        double heading = location.hasBearing() && location.getSpeed() > 3 ? location.getBearing() : Double.NaN;
        double tolerance = Math.max(46, location.getAccuracy() * 1.3);
        double lat = location.getLatitude(), lon = location.getLongitude();
        mainMatch = data.main.match(lat, lon, heading, hadFix ? progress : Double.NaN, 0, data.main.length() + 1);
        boolean mainClose = mainMatch.error() <= tolerance && aligned(mainMatch, heading);
        onRoute = false;
        if (selected != null && phase == Phase.STOPPED) {
            onRoute = distanceTo(location, selected.inbound.pointAt(selected.inbound.length())) <= tolerance;
            return;
        }
        if (selected != null && (phase == Phase.RETURN || phase == Phase.TO_STOP)) {
            boolean returning = phase == Phase.RETURN;
            Route branch = returning ? selected.outbound : selected.inbound;
            Match match = branch.match(lat, lon, heading, branchMatch == null ? Double.NaN : branchMatch.meters(),
                    0, branch.length() + 1);
            boolean branchClose = match.error() <= tolerance && aligned(match, heading);
            if (returning && mainClose && mainMatch.meters() >= selected.rejoin - 12
                    && (match.meters() >= branch.length() - 22 || !branchClose)) {
                cancelStop();
            } else if (branchClose) {
                branchMatch = match;
                onRoute = true;
                if (!returning && branch.length() - branchMatch.meters() < 37) {
                    phase = Phase.STOPPED;
                }
                return;
            } else {
                return;
            }
        }
        if (selected != null && ((mainClose && mainMatch.meters() >= selected.fork - 75)
                || (!mainClose && Math.abs(progress - selected.fork) < 180))) {
            Match match = selected.inbound.match(lat, lon, heading, Double.NaN, 0, selected.inbound.length() + 1);
            if (match.error() <= tolerance && aligned(match, heading)
                    && (match.error() + 12 < mainMatch.error() || match.meters() > 35)
                    && (mainMatch.meters() < selected.fork + 270 || match.error() + 12 < mainMatch.error())) {
                branchMatch = match;
                phase = Phase.TO_STOP;
                onRoute = true;
                return;
            }
            if (mainClose && mainMatch.meters() > selected.fork + 270) {
                cancelStop();
                missedUntil = SystemClock.elapsedRealtime() + 10_000;
            }
        }
        if (!mainClose) return;
        onRoute = true;
        if (hadFix && Math.abs(mainMatch.meters() - progress) > 2000) {
            history.clear();
            lastSample = 0;
        }
        progress = mainMatch.meters();
        destinationReached = data.main.length() - progress < 35;
        ensureRequiredStop();
        sample(location.getElapsedRealtimeNanos() / 1_000_000);
    }

    private boolean aligned(Match match, double heading) {
        return Double.isNaN(heading) || Math.abs((heading - match.bearing() + 540) % 360 - 180) < 100;
    }

    private void sample(long uptime) {
        if (uptime - lastSample < 4000) return;
        if (lastSample > 0 && uptime - lastSample > 120_000) history.clear();
        if (!history.isEmpty() && history.peekLast().routeTime() - data.main.timeAt(progress) > 10) history.clear();
        lastSample = uptime;
        history.addLast(new Reading(uptime, data.main.timeAt(progress)));
        while (!history.isEmpty() && uptime - history.peekFirst().uptime() > 3_600_000) history.removeFirst();
    }

    double timeFactor() {
        if (simulationSpeed > 0) return (data.main.length() / data.main.time()) / simulationSpeed;
        if (history.size() < 2) return 1;
        Reading first = history.peekFirst(), last = history.peekLast();
        double elapsed = (last.uptime() - first.uptime()) / 1000.0;
        double modeled = last.routeTime() - first.routeTime();
        if (elapsed < 50) return 1;
        // Blend route speed assumptions with real forward progress, up to the last hour.
        return clamp((elapsed + 150) / (Math.max(0, modeled) + 150), 0.57, 2.2);
    }

    boolean compatible(Stop stop) {
        if (stop.access.equals("tesla")) return false;
        if (stop.connectors.containsKey("CCS")) return true;
        return adapter && stop.connectors.containsKey("NACS");
    }

    Instant borderEta(Instant from) {
        return from.plusSeconds(Math.round(Math.max(0, data.main.timeAt(data.border) - data.main.timeAt(progress))
                * timeFactor()));
    }

    Option option(Stop stop, Instant now) {
        boolean canCharge = compatible(stop);
        double sameStretch = data.main.timeAt(stop.rejoin) - data.main.timeAt(stop.fork);
        long detourSeconds = Math.round(Math.max(0, stop.inbound.time() + stop.outbound.time() - sameStretch));
        if (isAwayFromRoute()) {
            return new Option(stop, distanceTo(fix, stop.point), 0, detourSeconds, null,
                    canCharge ? serviceWithoutEta(stop.charger) : Open.ABSENT,
                    serviceWithoutEta(stop.food), serviceWithoutEta(stop.rest), canCharge);
        }

        double start = progress;
        double extraSeconds = 0;
        double extraDistance = 0;
        if (selected != null && phase != Phase.MAIN && stop != selected) {
            start = selected.rejoin;
            double onReturn = phase == Phase.RETURN && branchMatch != null ? branchMatch.meters() : 0;
            extraSeconds = selected.outbound.time() - selected.outbound.timeAt(onReturn);
            extraDistance = selected.outbound.length() - onReturn;
        }
        double routeSeconds = Math.max(0, data.main.timeAt(stop.fork) - data.main.timeAt(start));
        double meters = Math.max(0, stop.fork - start) + stop.inbound.length() + extraDistance;
        double inboundSeconds = stop.inbound.time();
        if (stop == selected && phase == Phase.TO_STOP && branchMatch != null) {
            meters = Math.max(0, stop.inbound.length() - branchMatch.meters());
            routeSeconds = 0;
            inboundSeconds -= stop.inbound.timeAt(branchMatch.meters());
        }
        if (stop == selected && phase == Phase.STOPPED) {
            meters = routeSeconds = inboundSeconds = 0;
        }
        long seconds = Math.round(routeSeconds * timeFactor() + inboundSeconds + extraSeconds);
        if (start < data.border && stop.bc != data.southbound) seconds += borderDelay * 60L;
        Instant eta = now.plusSeconds(seconds);
        return new Option(stop, meters, seconds, detourSeconds, eta,
                canCharge ? stop.charger.at(stop.local(eta)) : Open.ABSENT,
                stop.food.at(stop.local(eta)), stop.rest.at(stop.local(eta)), canCharge);
    }

    private Open serviceWithoutEta(Hours hours) {
        if (hours.name.isEmpty()) return Open.ABSENT;
        return hours.spec.equals("24h") ? Open.OPEN : Open.UNKNOWN;
    }

    private double distanceTo(Location from, Point to) {
        float[] meters = new float[1];
        Location.distanceBetween(from.getLatitude(), from.getLongitude(), to.lat(), to.lon(), meters);
        return meters[0];
    }

    List<Option> upcoming(Instant from, Filter filter) {
        List<Option> options = new ArrayList<>();
        boolean direct = isAwayFromRoute();
        double start = phase == Phase.MAIN || selected == null ? progress : selected.rejoin;
        for (Stop stop : data.stops) {
            if (stop == selected || (!direct && stop.fork < start)) continue;
            Option option = option(stop, from);
            boolean include = switch (filter) {
                case CHARGE -> option.charge() != Open.ABSENT;
                case FOOD -> option.food() != Open.ABSENT;
                case RESTROOM -> option.rest() != Open.ABSENT;
                case RECOMMENDED -> option.charge() != Open.ABSENT || option.food() != Open.ABSENT || option.rest() != Open.ABSENT;
            };
            if (include) options.add(option);
        }
        if (direct) {
            options.sort(Comparator.comparingDouble(Option::meters));
            return options;
        }
        int fullServiceWindow = fresh() ? 5400 : 9000;
        options.sort(Comparator.comparingInt((Option option) -> {
            if (filter == Filter.RECOMMENDED) {
                if (option.servicesOpen() == 3 && option.travelSeconds() <= fullServiceWindow) return 0;
                return option.servicesOpen() > 0 ? 1 : 2;
            }
            Open service = switch (filter) {
                case CHARGE -> option.charge();
                case FOOD -> option.food();
                default -> option.rest();
            };
            return service == Open.OPEN ? 0 : service == Open.UNKNOWN ? 1 : 2;
        }).thenComparingLong(Option::travelSeconds));
        return options;
    }

    void ensureRequiredStop() {
        if (requiredStop != null && !requiredSkipped && selected == null && progress < requiredStop.fork) {
            select(requiredStop);
        }
    }

    void skipRequiredStop() {
        if (requiredStop == null) return;
        requiredSkipped = true;
        if (selected == requiredStop) cancelStop();
    }

    void select(Stop stop) {
        if (stop == requiredStop) requiredSkipped = false;
        selected = stop;
        phase = Phase.MAIN;
        branchMatch = null;
        missedUntil = 0;
        destinationReached = false;
    }

    void cancelStop() {
        selected = null;
        phase = Phase.MAIN;
        branchMatch = null;
        missedUntil = 0;
    }

    void resumeTrip() {
        if (phase != Phase.STOPPED) return;
        phase = Phase.RETURN;
        branchMatch = null;
        history.clear();
        lastSample = 0;
    }

    Cue nextCue() {
        if (destinationReached || phase == Phase.STOPPED) return null;
        if (phase == Phase.TO_STOP || phase == Phase.RETURN) {
            Route branch = phase == Phase.TO_STOP ? selected.inbound : selected.outbound;
            double position = branchMatch == null ? 0 : branchMatch.meters();
            Cue cue = findCue(branch, position, branch.length() + 1, phase.name());
            if (cue != null) return cue;
            String text = phase == Phase.TO_STOP ? "Arrive at " + selected.name : "Rejoin the route to " + data.destination();
            return new Cue(new Step(branch.length(), text, "straight", "arrive"),
                    Math.max(0, branch.length() - position), phase.name());
        }
        Cue cue = findCue(data.main, progress, selected == null ? data.main.length() + 1 : selected.fork - 3, "main");
        if (cue != null || selected == null) return cue;
        Step first = selected.inbound.steps.isEmpty()
                ? new Step(0, "Follow the exit to " + selected.name, "right", "turn") : selected.inbound.steps.get(0);
        double distance = Math.max(selected.fork - progress + first.meters(), 0);
        return new Cue(first, distance, Phase.TO_STOP.name());
    }

    private Cue findCue(Route route, double at, double upper, String label) {
        for (Step step : route.steps) {
            if (step.meters() >= at - 12 && step.meters() < upper && !step.kind().equals("depart")) {
                return new Cue(step, Math.max(0, step.meters() - at), label);
            }
        }
        return null;
    }
}
