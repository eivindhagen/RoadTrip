package com.roadtrip.corridor;

import android.content.res.AssetManager;
import android.util.JsonReader;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class TripData {
    static final ZoneId WASHINGTON = ZoneId.of("America/Los_Angeles");
    static final ZoneId BRITISH_COLUMBIA = ZoneOffset.ofHours(-7);

    final Route main;
    final double border;
    final List<Stop> stops = new ArrayList<>();
    final List<Road> roads;
    final String date;
    final boolean southbound;

    TripData(AssetManager assets, boolean southbound, boolean pacificHighway, List<Road> sharedRoads) throws Exception {
        this(read(assets, packFile(southbound, pacificHighway)), southbound,
                sharedRoads == null ? loadRoads(assets) : sharedRoads);
    }

    /** Parses a trip pack from its JSON text. Used directly by unit tests. */
    TripData(String packJson, boolean southbound, List<Road> roads) throws Exception {
        this.southbound = southbound;
        JSONObject pack = new JSONObject(packJson);
        date = pack.getString("date");
        JSONObject route = pack.getJSONObject("route");
        main = new Route(route);
        border = route.getDouble("border");
        JSONArray places = pack.getJSONArray("stops");
        for (int i = 0; i < places.length(); i++) {
            stops.add(new Stop(places.getJSONObject(i)));
        }
        this.roads = roads;
    }

    static String packFile(boolean southbound, boolean pacificHighway) {
        return "trip" + (southbound ? "_south" : "") + (pacificHighway ? "_pacific" : "") + ".json";
    }

    private static List<Road> loadRoads(AssetManager assets) throws IOException {
        List<Road> result = new ArrayList<>();
        try (JsonReader reader = new JsonReader(new InputStreamReader(assets.open("roads.json"), StandardCharsets.UTF_8))) {
            reader.beginArray();
            while (reader.hasNext()) result.add(new Road(reader));
            reader.endArray();
        }
        return result;
    }

    String destination() {
        return southbound ? "Vancouver, WA" : "Whistler Blackcomb";
    }

    String origin() {
        return southbound ? "Whistler Blackcomb" : "Vancouver, WA";
    }

    boolean inBritishColumbia(double at) {
        return (at >= border) != southbound;
    }

    private static String read(AssetManager assets, String file) throws IOException {
        try (InputStream stream = assets.open(file); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int size;
            while ((size = stream.read(buffer)) != -1) {
                output.write(buffer, 0, size);
            }
            return new String(output.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    static final class Road {
        final String kind;
        final String name;
        final double[] lat, lon;
        final double minLat, maxLat, minLon, maxLon;

        Road(JsonReader reader) throws IOException {
            reader.beginArray();
            kind = reader.nextString();
            name = reader.nextString();
            double[] latitudes = new double[16];
            double[] longitudes = new double[16];
            int count = 0;
            double south = 90, north = -90, west = 180, east = -180;
            reader.beginArray();
            while (reader.hasNext()) {
                if (count == latitudes.length) {
                    latitudes = Arrays.copyOf(latitudes, count * 2);
                    longitudes = Arrays.copyOf(longitudes, count * 2);
                }
                reader.beginArray();
                double latitude = reader.nextDouble();
                double longitude = reader.nextDouble();
                reader.endArray();
                latitudes[count] = latitude;
                longitudes[count++] = longitude;
                south = Math.min(south, latitude);
                north = Math.max(north, latitude);
                west = Math.min(west, longitude);
                east = Math.max(east, longitude);
            }
            reader.endArray();
            reader.endArray();
            lat = Arrays.copyOf(latitudes, count);
            lon = Arrays.copyOf(longitudes, count);
            minLat = south;
            maxLat = north;
            minLon = west;
            maxLon = east;
        }
    }

    record Step(double meters, String instruction, String direction, String kind) {}
    record Point(double lat, double lon) {}
    record Match(double meters, double error, double bearing) {}

    static final class Route {
        final double[] lat, lon, meters, seconds;
        final List<Step> steps = new ArrayList<>();

        Route(JSONObject json) throws Exception {
            JSONArray points = json.getJSONArray("p");
            int count = points.length();
            lat = new double[count];
            lon = new double[count];
            meters = new double[count];
            seconds = new double[count];
            for (int i = 0; i < count; i++) {
                JSONArray row = points.getJSONArray(i);
                lat[i] = row.getDouble(0);
                lon[i] = row.getDouble(1);
                meters[i] = row.getDouble(2);
                seconds[i] = row.getDouble(3);
            }
            JSONArray turns = json.getJSONArray("steps");
            for (int i = 0; i < turns.length(); i++) {
                JSONArray row = turns.getJSONArray(i);
                steps.add(new Step(row.getDouble(0), row.getString(1), row.getString(2), row.getString(3)));
            }
        }

        double length() {
            return meters[meters.length - 1];
        }

        double time() {
            return seconds[seconds.length - 1];
        }

        int index(double at) {
            int result = Arrays.binarySearch(meters, at);
            return result >= 0 ? result : Math.max(0, Math.min(meters.length - 1, -result - 2));
        }

        double timeAt(double at) {
            int i = index(at);
            return interpolate(seconds, i, at);
        }

        Point pointAt(double at) {
            int i = index(at);
            return new Point(interpolate(lat, i, at), interpolate(lon, i, at));
        }

        private double interpolate(double[] values, int i, double at) {
            if (i + 1 == meters.length || meters[i + 1] == meters[i]) {
                return values[i];
            }
            double fraction = clamp((at - meters[i]) / (meters[i + 1] - meters[i]), 0, 1);
            return values[i] + fraction * (values[i + 1] - values[i]);
        }

        Match match(double fixLat, double fixLon, double heading, double reference, double lower, double upper) {
            double longitudeScale = Math.cos(Math.toRadians(fixLat)) * 111195;
            double best = Double.POSITIVE_INFINITY;
            Match result = null;
            for (int i = index(lower); i + 1 < lat.length && meters[i] < upper; i++) {
                double x = (lon[i] - fixLon) * longitudeScale;
                double y = (lat[i] - fixLat) * 111195;
                double dx = (lon[i + 1] - lon[i]) * longitudeScale;
                double dy = (lat[i + 1] - lat[i]) * 111195;
                double lengthSquared = dx * dx + dy * dy;
                if (lengthSquared < 0.01) {
                    continue;
                }
                double t = clamp(-(x * dx + y * dy) / lengthSquared, 0, 1);
                double distance = Math.hypot(x + t * dx, y + t * dy);
                double along = meters[i] + t * (meters[i + 1] - meters[i]);
                double bearing = (Math.toDegrees(Math.atan2(dx, dy)) + 360) % 360;
                double angle = Math.abs((bearing - heading + 540) % 360 - 180);
                double score = distance + (Double.isNaN(heading) ? 0 : angle * 0.48);
                if (Double.isFinite(reference)) {
                    score += Math.min(60, Math.abs(along - reference) * 0.018);
                }
                if (score < best && along >= lower - 1 && along <= upper + 1) {
                    result = new Match(along, distance, bearing);
                    best = score;
                }
            }
            if (result == null) {
                return new Match(0, Double.POSITIVE_INFINITY, 0);
            }
            return result;
        }
    }

    enum Open { OPEN, CLOSED, UNKNOWN, ABSENT }

    static final class Hours {
        final String spec;
        final String name;

        Hours(String spec, String name) {
            this.spec = spec;
            this.name = name;
        }

        Open at(ZonedDateTime time) {
            if (name.isEmpty()) return Open.ABSENT;
            if (spec.isEmpty()) return Open.UNKNOWN;
            if (spec.equals("24h")) return Open.OPEN;
            String[] days = spec.split("\\|", -1);
            int today = time.getDayOfWeek().getValue() - 1;
            int yesterday = (today + 6) % 7;
            LocalTime clock = time.toLocalTime();
            return within(days[days.length == 1 ? 0 : today], clock, false)
                    || within(days[days.length == 1 ? 0 : yesterday], clock, true) ? Open.OPEN : Open.CLOSED;
        }

        private boolean within(String ranges, LocalTime time, boolean carried) {
            for (String range : ranges.split(",")) {
                if (range.isEmpty()) continue;
                String[] limits = range.split("-");
                LocalTime start = LocalTime.parse(limits[0]);
                LocalTime end = LocalTime.parse(limits[1]);
                boolean overnight = !end.isAfter(start);
                if (carried ? overnight && time.isBefore(end)
                        : !time.isBefore(start) && (overnight || time.isBefore(end))) return true;
            }
            return false;
        }
    }

    static final class Stop {
        final String id, name, town, address, network, confirmed, access, chargerText, serviceUrl, chargerUrl, phone;
        final int ports;
        final Hours charger, food, rest;
        final Map<String, Integer> connectors = new LinkedHashMap<>();
        final Route inbound, outbound;
        final Point point;
        final double fork, rejoin;
        final boolean bc, required;

        Stop(JSONObject json) throws Exception {
            id = json.getString("id");
            name = json.getString("name");
            town = json.getString("town");
            address = json.getString("address");
            network = json.optString("network");
            confirmed = json.optString("confirmed", "");
            access = json.optString("access");
            chargerText = json.optString("chargerText");
            serviceUrl = json.optString("serviceUrl");
            chargerUrl = json.optString("chargerUrl");
            phone = json.optString("phone");
            ports = json.optInt("ports");
            charger = new Hours(json.optString("charger"), network);
            food = new Hours(json.optString("food"), json.optString("foodName"));
            rest = new Hours(json.optString("rest"), json.optString("restName"));
            JSONObject plugs = json.optJSONObject("plugs");
            if (plugs != null) {
                plugs.keys().forEachRemaining(plug -> connectors.put(plug, plugs.optInt(plug)));
            }
            JSONArray coords = json.getJSONArray("coord");
            point = new Point(coords.getDouble(1), coords.getDouble(0));
            inbound = new Route(json.getJSONObject("inbound"));
            outbound = new Route(json.getJSONObject("outbound"));
            fork = json.getDouble("fork");
            rejoin = json.getDouble("rejoin");
            bc = json.optBoolean("bc");
            required = json.optBoolean("required");
        }

        ZonedDateTime local(Instant time) {
            return time.atZone(bc ? BRITISH_COLUMBIA : WASHINGTON);
        }
    }

    static double clamp(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }
}
