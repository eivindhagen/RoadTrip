package com.roadtrip.corridor;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.media.AudioAttributes;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.speech.tts.TextToSpeech;
import android.speech.tts.Voice;
import android.view.ContextThemeWrapper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import static com.roadtrip.corridor.TripData.*;
import static com.roadtrip.corridor.TripEngine.*;

public final class MainActivity extends Activity implements LocationListener {
    private record Palette(int background, int panel, int divider, int text, int muted,
                           int accent, int onAccent, int amber, int ripple) {}
    private static final Palette LIGHT = new Palette(0xfff8faf9, 0xffe8f0ed, 0xffc8d8d2,
            0xff152b28, 0xff465f59, 0xff006556, 0xffffffff, 0xff784500, 0x26006556);
    private static final Palette DARK = new Palette(0xff101e20, 0xff192c2e, 0xff304849,
            0xffeff8f4, 0xffb0c7c2, 0xff8ae1cd, 0xff101e20, 0xffffc670, 0x337ae6d1);
    private static final DateTimeFormatter DATE_CLOCK = DateTimeFormatter.ofPattern("EEE h:mm a", Locale.US);
    private static final Instant PLANNED_BORDER = LocalDateTime.of(2026, 12, 11, 16, 30)
            .atZone(WASHINGTON).toInstant();
    private static final String[] AREAS = {"All areas", "Vancouver WA to Centralia", "Olympia to Tacoma",
            "Seattle to Everett", "Marysville to Blaine", "Surrey to West Vancouver", "Sea to Sky and Whistler"};
    private static final double[] AREA_LIMITS = {46.75, 47.35, 48.04, 49.0, 49.40};
    private static final String CBP = "https://bwt.cbp.gov/";
    private static final String CBSA = "https://www.cbsa-asfc.gc.ca/bwt-taf/menu-eng.html";
    private static final String WSDOT = "https://wsdot.wa.gov/travel/roads-bridges/border-crossings";
    private static final String DRIVE_BC = "https://www.drivebc.ca/";

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (simEnabled && engine != null && foreground) {
                long now = SystemClock.elapsedRealtime();
                double elapsed = simLastTick == 0 ? 0 : Math.min(2, (now - simLastTick) / 1000.0);
                simLastTick = now;
                if (map == null || !map.isDraggingSimulationMarker()) {
                    simMeters = sim.advance(engine.data, simMeters, simSpeed * 1609.344 / 3600 * elapsed,
                            engine.selected, engine.phase);
                }
                updateSimulation(false);
                updateExitOffer();
            }
            refresh(false);
            handler.postDelayed(this, 1000);
        }
    };
    private LocationManager locations;
    private SharedPreferences preferences;
    private TripEngine engine;
    private record RoutePair(TripData peaceArch, TripData pacificHighway) {}
    private RoutePair northTrips, southTrips;
    private boolean southbound;
    private boolean simEnabled, realSouthbound, realPacific;
    private double simMeters;
    private final SimDrive sim = new SimDrive();
    private AlertDialog exitOffer;
    private TextView exitOfferText;
    private Stop exitOfferStop;
    private int simSpeed = 60;
    private long simLastTick;
    private int reverseFixes;
    private long reverseStarted;
    private boolean usePacific, voiceEnabled, listening, offlineVoice, foreground;
    private boolean darkMode;
    private Palette palette;
    private ContextThemeWrapper themedContext;
    private boolean planEnabled;
    private int areaIndex;
    private List<Option> routeOptions = Collections.emptyList();
    private List<String> displayedStopIds = Collections.emptyList();
    private record StopCard(TextView distance, TextView services, TextView arrival, TextView detour) {}
    private final List<StopCard> cards = new ArrayList<>();
    private Set<String> visibleStopIds;
    private long lastListRender = -15_000;
    private String renderedListState = "";
    private String lastSpoken = "";
    private Filter filter = Filter.RECOMMENDED;
    private TextToSpeech speech;
    private CorridorMap map;
    private LinearLayout root, list, filters;
    private ScrollView listScroll;
    private TextView crossing, maneuver, maneuverDistance, status, stopSummary, navigationAction, gpsAction, settings;
    private TextView planDescription, listTitle, directionButton, areaButton;
    private final List<TextView> filterButtons = new ArrayList<>();
    private final Map<String, Integer> stopColors = new HashMap<>();
    private boolean updatingCards, compactPortrait, scrollToNearest = true;

    @Override
    protected void onCreate(Bundle state) {
        preferences = getSharedPreferences("trip", MODE_PRIVATE);
        darkMode = preferences.getBoolean("darkMode", false);
        setTheme(darkMode ? R.style.AppTheme_Dark : R.style.AppTheme);
        super.onCreate(state);
        applyAppearance();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        southbound = preferences.getBoolean("southbound", false);
        usePacific = preferredCrossing();
        voiceEnabled = preferences.getBoolean("voice", true);
        planEnabled = preferences.getBoolean("plan", true);
        locations = getSystemService(LocationManager.class);
        speech = new TextToSpeech(this, this::configureSpeech);
        showLoading("Loading offline trip");
        new Thread(() -> {
            try {
                TripData northPeace = new TripData(getAssets(), false, false, null);
                northTrips = new RoutePair(northPeace, new TripData(getAssets(), false, true, northPeace.roads));
                southTrips = new RoutePair(new TripData(getAssets(), true, false, northPeace.roads),
                        new TripData(getAssets(), true, true, northPeace.roads));
                runOnUiThread(() -> {
                    if (isDestroyed()) return;
                    createEngine();
                    renderLayout();
                    if (foreground) startLocation();
                    refresh(true);
                });
            } catch (Exception error) {
                android.util.Log.e("RoadTrip", "Could not load trip pack", error);
                runOnUiThread(() -> showLoading("The bundled trip data could not be loaded."));
            }
        }, "offline-trip-loader").start();
    }

    private void createEngine() {
        RoutePair direction = southbound ? southTrips : northTrips;
        engine = new TripEngine(usePacific ? direction.pacificHighway() : direction.peaceArch());
        displayedStopIds = Collections.emptyList();
        engine.adapter = preferences.getBoolean("adapter", true);
        engine.borderDelay = preferences.getInt("borderDelay", 0);
        String prefix = (southbound ? "south." : "") + (usePacific ? "pacific." : "peace.");
        engine.progress = TripData.clamp(preferences.getFloat(prefix + "progress", 0), 0, engine.data.main.length());
        engine.requiredSkipped = preferences.getBoolean(prefix + "requiredSkipped", false);
        String stopId = preferences.getString(prefix + "stop", "");
        for (Stop stop : engine.data.stops) {
            if (stop.id.equals(stopId)) {
                engine.select(stop);
                engine.phase = Phase.valueOf(preferences.getString(prefix + "phase", Phase.MAIN.name()));
                break;
            }
        }
        engine.ensureRequiredStop();
        lastSpoken = "";
    }

    private void saveProgress() {
        if (engine == null || simEnabled) return;
        String prefix = (southbound ? "south." : "") + (usePacific ? "pacific." : "peace.");
        preferences.edit().putFloat(prefix + "progress", (float) engine.progress)
                .putString(prefix + "stop", engine.selected == null ? "" : engine.selected.id)
                .putString(prefix + "phase", engine.phase.name())
                .putBoolean(prefix + "requiredSkipped", engine.requiredSkipped).apply();
    }

    private void applyAppearance() {
        palette = darkMode ? DARK : LIGHT;
        themedContext = new ContextThemeWrapper(this, darkMode ? R.style.AppTheme_Dark : R.style.AppTheme);
        getWindow().setStatusBarColor(palette.background());
        getWindow().setNavigationBarColor(palette.background());
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController controller = getWindow().getDecorView().getWindowInsetsController();
            int bars = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                    | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            if (controller != null) controller.setSystemBarsAppearance(darkMode ? 0 : bars, bars);
        } else {
            View decor = getWindow().getDecorView();
            int bars = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            int visibility = decor.getSystemUiVisibility() & ~bars;
            decor.setSystemUiVisibility(darkMode ? visibility : visibility | bars);
        }
    }

    private void showLoading(String message) {
        TextView text = text(message, 17, palette.text(), true);
        text.setGravity(Gravity.CENTER);
        text.setBackgroundColor(palette.background());
        setContentView(text);
    }

    private void renderLayout() {
        root = column();
        root.setBackgroundColor(palette.background());
        setContentView(root);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                root.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            }
            return insets;
        });
        if (Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);
        root.requestApplyInsets();

        LinearLayout header = row();
        header.setPadding(dp(10), dp(5), dp(9), dp(6));
        LinearLayout titles = column();
        directionButton = control("", v -> chooseDirection());
        directionButton.setTextSize(19);
        directionButton.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        directionButton.setPadding(dp(9), 0, dp(6), 0);
        titles.addView(directionButton, new LinearLayout.LayoutParams(-1, -2));
        crossing = text("", 12, palette.muted(), false);
        crossing.setPadding(dp(9), dp(3), 0, 0);
        titles.addView(crossing);
        header.addView(titles, weightedWidth());
        TextView route = control("Map", v -> map.setOverview(!map.isOverview() && !map.isExploring()));
        LinearLayout.LayoutParams routeParams = new LinearLayout.LayoutParams(-2, -2);
        routeParams.setMargins(dp(5), 0, dp(5), 0);
        header.addView(route, routeParams);
        settings = control("Trip", v -> showSettings());
        settings.setContentDescription("Trip settings and online road conditions");
        header.addView(settings);
        root.addView(header);
        line(root);

        Configuration config = getResources().getConfiguration();
        boolean landscape = config.orientation == Configuration.ORIENTATION_LANDSCAPE;
        compactPortrait = !landscape && config.screenHeightDp < 650;
        LinearLayout body = landscape ? row() : column();
        root.addView(body, new LinearLayout.LayoutParams(-1, 0, 1));
        LinearLayout navigation = column();
        LinearLayout stops = column();
        if (landscape) {
            body.addView(navigation, new LinearLayout.LayoutParams(0, -1, 1.08f));
            body.addView(stops, new LinearLayout.LayoutParams(0, -1, 1f));
        } else {
            body.addView(navigation, new LinearLayout.LayoutParams(-1, 0, compactPortrait ? 0.88f : 1.0f));
            body.addView(stops, new LinearLayout.LayoutParams(-1, 0, compactPortrait ? 1.22f : 1.12f));
        }

        LinearLayout navRow = row();
        navRow.setPadding(dp(14), dp(7), dp(12), dp(7));
        navRow.setBackgroundColor(palette.panel());
        maneuverDistance = text("", 19, palette.accent(), true);
        maneuverDistance.setPadding(0, 0, dp(12), 0);
        navRow.addView(maneuverDistance);
        maneuver = text("", 16, palette.text(), true);

        navRow.addView(maneuver, weightedWidth());
        navigation.addView(navRow);
        if (map == null) map = new CorridorMap(this);
        if (map.getParent() instanceof ViewGroup parent) parent.removeView(map);
        map.setDarkMode(darkMode);
        map.setSimulation(simEnabled, position -> { simMeters = position; updateSimulation(true); },
                this::showSimulationControls, this::setSimulationDirection);
        android.widget.FrameLayout mapFrame = new android.widget.FrameLayout(this);
        mapFrame.addView(map, new android.widget.FrameLayout.LayoutParams(-1, -1));
        TextView zoom = control("Zoom", v -> {
            if (map.isExploring()) map.setOverview(false);
            else map.toggleZoom();
        });
        Runnable updateMapControls = () -> {
            boolean canFollow = map.isOverview() || map.isExploring();
            route.setText(canFollow ? "Ahead" : "Map");
            route.setContentDescription(canFollow ? "Show road ahead" : "Show full route");
            zoom.setText(map.isExploring() ? "Recenter" : "Zoom");
            zoom.setContentDescription(map.isExploring() ? "Recenter on the road ahead" : "Change map zoom");
            if (!map.isExploring() && visibleStopIds != null) {
                visibleStopIds = null;
                resetListScroll();
                updateStopList(false);
            }
        };
        map.setManualViewportListener(this::syncListWithMap);
        zoom.addOnLayoutChangeListener((view, l, t, r, b, ol, ot, or, ob) -> map.setControlSize(r - l, b - t));
        map.setViewportListener(updateMapControls);
        updateMapControls.run();
        android.widget.FrameLayout.LayoutParams zoomPosition = new android.widget.FrameLayout.LayoutParams(
                -2, -2, Gravity.TOP | Gravity.END);
        zoomPosition.setMargins(0, dp(5), dp(6), 0);
        mapFrame.addView(zoom, zoomPosition);
        navigation.addView(mapFrame, new LinearLayout.LayoutParams(-1, 0, 1));

        LinearLayout statusBar = row();
        statusBar.setPadding(dp(14), 0, dp(6), 0);
        statusBar.setMinimumHeight(dp(38));
        status = text("", 12, palette.muted(), false);
        statusBar.addView(status, weightedWidth());
        gpsAction = control("Enable GPS", v -> requestGps());
        statusBar.addView(gpsAction);
        navigation.addView(statusBar);

        line(stops);
        LinearLayout selectedRow = row();
        selectedRow.setPadding(dp(14), 0, dp(6), 0);
        stopSummary = text("", 14, palette.text(), true);
        selectedRow.addView(stopSummary, weightedWidth());
        navigationAction = control("", v -> {
            if (engine.phase == Phase.STOPPED) {
                engine.resumeTrip();
                map.setOverview(false);
            } else if (engine.selected != null && engine.selected.required) {
                engine.skipRequiredStop();
            } else {
                engine.cancelStop();
                engine.ensureRequiredStop();
            }
            lastSpoken = "";
            saveProgress();
            refresh(true);
        });
        selectedRow.addView(navigationAction);
        selectedRow.setVisibility(View.GONE);
        stops.addView(selectedRow);

        LinearLayout listHeader = row();
        listHeader.setPadding(dp(14), dp(3), dp(6), 0);
        listTitle = text("Upcoming stops", 19, palette.text(), true);
        listHeader.addView(listTitle, weightedWidth());
        areaButton = control("All areas ▾", v -> chooseArea());
        areaButton.setContentDescription("Choose an area along the trip");
        listHeader.addView(areaButton);
        stops.addView(listHeader);
        planDescription = text("", 12, palette.muted(), false);
        planDescription.setPadding(dp(14), 0, dp(10), dp(6));
        stops.addView(planDescription);

        filters = row();
        filters.setPadding(dp(9), 0, dp(9), dp(4));
        filterButtons.clear();
        String[] labels = {"Best", "Charge", "Food", "Restroom"};
        for (int i = 0; i < labels.length; i++) {
            Filter value = Filter.values()[i];
            TextView item = control(labels[i], v -> {
                filter = value;
                resetListScroll();
                refresh(true);
            });
            item.setTextSize(12);
            item.setPadding(dp(2), 0, dp(2), 0);
            filterButtons.add(item);
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-2, -2, 1);
            params.setMargins(dp(2), 0, dp(2), 0);
            filters.addView(item, params);
        }
        HorizontalScrollView filterScroll = new HorizontalScrollView(themedContext);
        filterScroll.setFillViewport(true);
        filterScroll.setHorizontalScrollBarEnabled(false);
        filterScroll.addView(filters);
        stops.addView(filterScroll);

        listScroll = new ScrollView(themedContext);
        listScroll.setClipToPadding(false);
        listScroll.setFillViewport(false);
        listScroll.setPadding(dp(12), 0, dp(12), dp(7));
        list = column();
        displayedStopIds = Collections.emptyList();
        cards.clear();
        listScroll.addView(list);
        listScroll.setOnScrollChangeListener((view, x, y, priorX, priorY) -> {
            if (y != priorY && !updatingCards) frameVisibleStops();
        });
        listScroll.addOnLayoutChangeListener((view, l, t, r, b, ol, ot, or, ob) -> {
            if (map.isFramingStops() && !updatingCards) frameVisibleStops();
        });
        stops.addView(listScroll, new LinearLayout.LayoutParams(-1, 0, 1));
    }

    private Instant etaBase() {
        Instant now = Instant.now();
        if (southbound || engine.fresh() || !planEnabled || now.isAfter(PLANNED_BORDER)) return now;
        double seconds = engine.data.main.timeAt(engine.data.border) - engine.data.main.timeAt(engine.progress);
        return PLANNED_BORDER.minusSeconds(Math.round(Math.max(0, seconds)));
    }

    private void refresh(boolean forceList) {
        if (engine == null || map == null) return;
        boolean gps = engine.fresh();
        boolean direct = engine.isAwayFromRoute();
        ((View) maneuver.getParent()).setVisibility(compactPortrait && !gps ? View.GONE : View.VISIBLE);
        Instant base = etaBase();
        String crossingName = usePacific ? "Pacific Highway" : "Peace Arch";
        directionButton.setText(southbound ? "To Vancouver, WA ▾" : "To Whistler ▾");
        directionButton.setContentDescription("Trip direction. " + engine.data.destination());
        crossing.setText("Via " + crossingName);
        String locationText;
        if (!gps) {
            maneuverDistance.setText("");
            maneuver.setText("Preview from " + engine.data.origin());
            locationText = hasGpsPermission() ? "Waiting for precise GPS" : "Trip preview";
        } else if (engine.phase == Phase.STOPPED && !direct) {
            maneuverDistance.setText("");
            maneuver.setText("Arrived at " + engine.selected.name);
            locationText = "Offline map available";
        } else if (engine.destinationReached && engine.onRoute) {
            maneuverDistance.setText("");
            maneuver.setText("Arrived at " + engine.data.destination());
            locationText = "Offline map available";
        } else if (!engine.onRoute) {
            maneuverDistance.setText("");
            maneuver.setText("Driving ETAs begin on the highlighted route");
            locationText = engine.fix.getAccuracy() > 70
                    ? "GPS accuracy ±" + Math.round(engine.fix.getAccuracy()) + " m"
                    : "GPS active · outside the bundled route";
        } else if (engine.missedUntil > SystemClock.elapsedRealtime()) {
            maneuverDistance.setText("");
            maneuver.setText("Exit passed. Choose a stop ahead.");
            locationText = "GPS active";
        } else {
            Cue cue = engine.nextCue();
            maneuverDistance.setText(cue == null ? "" : shortDistance(cue.distance(), engine.data.inBritishColumbia(engine.progress)));
            maneuver.setText(cue == null ? "Continue toward " + engine.data.destination() : cue.step().instruction());
            locationText = engine.history.size() > 15 ? "GPS active · ETA uses driving progress" : "GPS active · ETA based on route speeds";
            if (cue != null) maybeSpeak(cue);
        }
        if (simEnabled) {
            map.setSimulationLabel(sim.label(engine.selected));
            locationText = "Sim mode · " + simSpeed + " mph";
            if (sim.parked()) locationText += " · at the stop";
            else if (sim.leg == SimDrive.Leg.INBOUND) locationText += " · taking the exit";
            else if (sim.leg == SimDrive.Leg.OUTBOUND) locationText += " · returning to route";
            else if (sim.exitTaken()) locationText += " · exit ahead";
        }
        status.setText(locationText);
        gpsAction.setVisibility(gps || simEnabled ? View.GONE : View.VISIBLE);
        gpsAction.setText(!hasGpsPermission() ? "Enable GPS"
                : !locations.isProviderEnabled(LocationManager.GPS_PROVIDER) ? "Location on" : "GPS help");

        ((View) stopSummary.getParent()).setVisibility(engine.selected == null ? View.GONE : View.VISIBLE);
        if (engine.selected != null) {
            Option chosen = engine.option(engine.selected, base);
            stopSummary.setText((engine.selected.required ? "Required · " : "") + engine.selected.name + (chosen.directDistance() || engine.phase == Phase.STOPPED || engine.phase == Phase.RETURN
                    ? "" : " · " + etaText(chosen)));
            navigationAction.setText(engine.phase == Phase.STOPPED ? "Resume drive"
                    : engine.selected.required ? "Skip stop" : "Cancel stop");
        }

        if (gps && engine.onRoute) {
            List<Option> ahead = engine.upcoming(base, filter);
            Option nearest = ahead.stream().min(Comparator.comparingDouble(Option::meters)).orElse(null);
            if (engine.selected != null && engine.phase != Phase.RETURN && engine.phase != Phase.STOPPED) {
                Option chosen = engine.option(engine.selected, base);
                if (nearest == null || chosen.meters() < nearest.meters()) nearest = chosen;
            }
            map.setNextStop(nearest == null ? null
                    : new CorridorMap.Marker(nearest.stop().point, stopColor(nearest.stop().id)));
        } else {
            map.setNextStop(null);
        }

        long now = SystemClock.elapsedRealtime();
        String listState = filter + "/" + gps + "/" + direct + "/" + engine.phase + "/" + (engine.selected == null ? "" : engine.selected.id)
                + "/" + areaIndex + "/" + southbound + "/" + usePacific + "/" + simEnabled;
        if (forceList || !listState.equals(renderedListState) || now - lastListRender > 11_000) {
            renderedListState = listState;
            lastListRender = now;
            areaButton.setText(areaIndex == 0 ? "All areas ▾" : "Area ▾");
            routeOptions = engine.upcoming(base, filter).stream()
                    .filter(option -> inSelectedArea(option.stop())).collect(java.util.stream.Collectors.toList());
            if (map.isBrowsing()) syncListWithMap();
            updateStopList(true);
            List<CorridorMap.Marker> markers = new ArrayList<>();
            for (Option option : routeOptions) {
                Stop stop = option.stop();
                markers.add(new CorridorMap.Marker(stop.point, stopColor(stop.id)));
            }
            boolean preview = !southbound && !gps && planEnabled && !Instant.now().isAfter(PLANNED_BORDER);
            planDescription.setVisibility(compactPortrait && !gps && !preview ? View.GONE : View.VISIBLE);
            if (direct) {
                planDescription.setText("Straight-line distances from your GPS position");
            } else if (!gps && !preview) {
                planDescription.setText("Route preview · connect GPS for live distances");
            } else if (engine.progress < engine.data.border) {
                Instant estimatedBorder = engine.borderEta(base);
                String borderTime = DATE_CLOCK.format(estimatedBorder.atZone(southbound ? BRITISH_COLUMBIA : WASHINGTON));
                planDescription.setText(preview ? "Trip preview · Fri 4:30 PM WA at border"
                        : "Border ETA " + borderTime + (southbound ? " BC" : " WA") + " · stop times are local");
            } else {
                planDescription.setText(southbound ? "Stop times are local to Washington" : "Stop times are local to B.C.");
            }
            map.update(engine, markers);
        } else {
            map.invalidate();
        }
    }

    private void syncListWithMap() {
        if (!map.isBrowsing() || listScroll == null) return;
        Set<String> next = new HashSet<>();
        for (Option option : routeOptions) {
            if (map.containsStop(option.stop())) next.add(option.stop().id);
        }
        if (next.equals(visibleStopIds)) return;
        boolean enteringScope = visibleStopIds == null;
        visibleStopIds = next;
        if (enteringScope) resetListScroll();
        updateStopList(false);
    }

    private void updateStopList(boolean refreshText) {
        if (list == null) return;
        listTitle.setText(visibleStopIds != null ? "Stops on map"
                : areaIndex != 0 ? AREAS[areaIndex]
                : engine.isAwayFromRoute() ? "Nearby trip stops" : "Upcoming stops");
        if (refreshText) {
            for (int i = 0; i < filterButtons.size(); i++) {
                TextView item = filterButtons.get(i);
                boolean active = Filter.values()[i] == filter;
                item.setSelected(active);
                item.setTextColor(active ? palette.onAccent() : palette.text());
                item.setBackground(touchBackground(active ? palette.accent() : palette.panel(), 8));
            }
        }

        List<Option> options = routeOptions;
        if (visibleStopIds != null) {
            options = new ArrayList<>();
            for (Option option : routeOptions) {
                if (visibleStopIds.contains(option.stop().id)) options.add(option);
            }
            options.sort(Comparator.comparingDouble(Option::meters));
        }
        options = new ArrayList<>(options);
        options.sort(Comparator.comparingDouble(Option::meters).reversed());
        List<String> ids = new ArrayList<>();
        for (Option option : options) ids.add(option.stop().id);
        boolean rebuilt = !ids.equals(displayedStopIds) || list.getChildCount() == 0
                || (ids.isEmpty() && refreshText);
        if (rebuilt) {
            displayedStopIds = ids;
            drawOptions(options);
            refreshText = true;
        }
        if (refreshText) {
            for (int i = 0; i < cards.size(); i++) {
                Option option = options.get(i);
                Stop stop = option.stop();
                StopCard card = cards.get(i);
                card.distance().setText(shortDistance(option.meters(), stop.bc));
                card.services().setText(services(option));
                card.services().setTextColor(option.servicesOpen() == 3 ? palette.amber() : palette.text());
                card.arrival().setText(option.directDistance() ? stop.town + " · ETA when on route"
                        : stop.town + " · " + etaText(option) + " · " + minutes(option.travelSeconds()));
                card.detour().setText("Detour " + detourText(option));
            }
        }
        if (!rebuilt) updatingCards = false;
    }

    private void drawOptions(List<Option> options) {
        ScrollView scroll = listScroll;
        int scrollY = scroll.getScrollY();
        updatingCards = true;
        list.removeAllViews();
        cards.clear();
        int count = options.size();
        if (count == 0) list.addView(text(visibleStopIds == null ? "No matching stops in this area."
                : "No matching stops in view. Pan or zoom out to see more.", 15, palette.muted(), false));
        for (int i = 0; i < count; i++) {
            Option option = options.get(i);
            Stop stop = option.stop();
            CorridorMap.Marker marker = new CorridorMap.Marker(stop.point, stopColor(stop.id));
            LinearLayout card = column();
            card.setPadding(dp(11), dp(8), dp(11), dp(8));
            card.setMinimumHeight(dp(91));
            card.setBackground(touchBackground(palette.panel(), 8));
            LinearLayout heading = row();
            heading.setGravity(Gravity.TOP);
            View dot = new View(this);
            GradientDrawable dotFill = new GradientDrawable();
            dotFill.setShape(GradientDrawable.OVAL);
            dotFill.setColor(marker.color());
            dotFill.setStroke(dp(1), palette.text());
            dot.setBackground(dotFill);
            LinearLayout.LayoutParams dotParams = new LinearLayout.LayoutParams(dp(12), dp(12));
            dotParams.setMarginEnd(dp(8));
            heading.addView(dot, dotParams);
            card.setTag(marker);
            TextView name = text(stop.name, 16, palette.text(), true);

            heading.addView(name, weightedWidth());
            TextView distance = text("", 15, palette.accent(), true);
            distance.setPadding(dp(8), 0, 0, 0);
            distance.setGravity(Gravity.END);
            heading.addView(distance);
            card.addView(heading);
            TextView serviceLine = text("", 13, palette.text(), false);
            TextView arrivalLine = text("", 12, palette.muted(), false);
            TextView detourLine = text("", 12, palette.muted(), true);
            card.addView(serviceLine);
            card.addView(arrivalLine);
            card.addView(detourLine);
            cards.add(new StopCard(distance, serviceLine, arrivalLine, detourLine));
            card.setFocusable(true);
            card.setOnClickListener(v -> showStop(option.stop()));
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
            params.setMargins(0, 0, 0, dp(5));
            list.addView(card, params);
        }
        scroll.post(() -> {
            if (scroll != listScroll) return;
            if (scrollToNearest) {
                scroll.fullScroll(View.FOCUS_DOWN);
                scrollToNearest = false;
            } else {
                scroll.scrollTo(0, scrollY);
            }
            updatingCards = false;
            if (map.isFramingStops()) frameVisibleStops();
        });
    }

    private int stopColor(String id) {
        Integer color = stopColors.get(id);
        if (color != null) return color;
        int index = stopColors.size();
        float hue = (203f + index * 137.50776f) % 360f;
        int next = Color.HSVToColor(new float[]{hue, 0.76f - 0.07f * ((index / 12) % 3),
                0.86f + 0.04f * ((index / 12) % 3)});
        stopColors.put(id, next);
        return next;
    }

    private void resetListScroll() {
        updatingCards = true;
        scrollToNearest = true;
    }

    private void frameVisibleStops() {
        if (listScroll.getHeight() == 0) return;
        int top = listScroll.getScrollY();
        int bottom = top + listScroll.getHeight() - listScroll.getPaddingBottom();
        List<CorridorMap.Marker> visible = new ArrayList<>();
        for (int i = 0; i < list.getChildCount(); i++) {
            View card = list.getChildAt(i);
            if (card.getTop() >= bottom) break;
            if (card.getBottom() > top && card.getTag() instanceof CorridorMap.Marker marker) {
                visible.add(marker);
            }
        }
        map.frameStops(visible);
    }

    private String services(Option item) {
        List<String> labels = new ArrayList<>();
        String charging = item.stop().connectors.containsKey("CCS") ? "Charge"
                : "Charge (NACS DC adapter)";
        addService(labels, charging, item.charge(), item.directDistance());
        addService(labels, "Food", item.food(), item.directDistance());
        addService(labels, "Restroom", item.rest(), item.directDistance());
        return String.join("  ·  ", labels);
    }

    private void addService(List<String> labels, String label, Open open, boolean direct) {
        if (open == Open.ABSENT) return;
        if (direct || open == Open.OPEN) labels.add(label);
        else if (open == Open.CLOSED) labels.add(label + " closed");
        else if (open == Open.UNKNOWN) labels.add(label + " hours unknown");
    }

    private void showStop(Stop stop) {
        Option option = engine.option(stop, etaBase());
        LinearLayout dialog = column();
        dialog.setPadding(dp(20), dp(5), dp(20), dp(10));
        dialog.addView(text(stop.address + ", " + stop.town, 15, palette.text(), false));
        if (stop.required) {
            dialog.addView(text("Required stop · confirm multi-day parking separately", 14, palette.amber(), true));
        }
        String arrival = option.directDistance() ? shortDistance(option.meters(), stop.bc) + " straight-line from you"
                : "ETA " + etaText(option) + " · " + minutes(option.travelSeconds());
        dialog.addView(text(arrival, 16, palette.accent(), true));
        dialog.addView(text("Detour " + detourText(option) + " driving vs. staying on the route", 13, palette.muted(), false));
        gap(dialog, 10);
        addHours(dialog, stop.charger, option.charge(), option.directDistance());
        if (option.compatible()) {
            List<String> plugs = new ArrayList<>();
            for (var entry : stop.connectors.entrySet()) {
                if (entry.getKey().equals("CHAdeMO") || (entry.getKey().equals("NACS") && !engine.adapter)) continue;
                plugs.add(entry.getKey() + (entry.getValue() > 0 ? " up to " + entry.getValue() + " kW" : ""));
            }
            dialog.addView(text(String.join(" / ", plugs) + " · Bolt up to 50 kW", 13, palette.muted(), false));
            if (!stop.connectors.containsKey("CCS")) {
                dialog.addView(text("Requires a GM / Tesla-approved NACS DC adapter", 13, palette.amber(), false));
            }
            if (!stop.confirmed.isEmpty()) dialog.addView(text("Registry confirmed " + stop.confirmed
                    + " · stall status is live only through the operator", 13, palette.muted(), false));
        }
        addHours(dialog, stop.food, option.food(), option.directDistance());
        addHours(dialog, stop.rest, option.rest(), option.directDistance());
        gap(dialog, 8);

        AlertDialog modal = modal(stop.name, dialog);
        if (!stop.chargerUrl.isEmpty() && option.compatible()) {
            String label = stop.chargerUrl.contains("pilotcompany.com") ? "See live charger status · Pilot"
                    : "Check the charging operator online";
            dialog.addView(control(label, v -> openLink(stop.chargerUrl)));
        }
        if (!stop.serviceUrl.isEmpty() && !stop.serviceUrl.equals(stop.chargerUrl)) {
            dialog.addView(control("Check venue hours online", v -> openLink(stop.serviceUrl)));
        }
        if (!stop.phone.isEmpty()) dialog.addView(control("Call location", v -> openLink("tel:" + stop.phone)));
        modal.setButton(AlertDialog.BUTTON_NEGATIVE, "Close", (d, w) -> {});
        modal.setButton(AlertDialog.BUTTON_POSITIVE, "Navigate to stop", (d, w) -> {
            engine.select(stop);
            if (engine.fresh()) {
                Location last = engine.fix;
                engine.fix = null;
                engine.accept(last);
            }
            lastSpoken = "";
            map.setOverview(false);
            saveProgress();
            refresh(true);
        });
        modal.show();
        modal.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(engine.phase == Phase.MAIN);
    }

    private void addHours(LinearLayout area, Hours hours, Open status, boolean direct) {
        if (status == Open.ABSENT) return;
        String message = switch (status) {
            case OPEN -> hours.spec.equals("24h") ? "24 hours" : "Scheduled open at ETA";
            case CLOSED -> "Scheduled closed at ETA";
            default -> direct && !hours.spec.isEmpty() ? "Arrival hours available on route" : "Hours unknown";
        };
        area.addView(text(hours.name + " · " + message, 14, status == Open.CLOSED ? palette.amber() : palette.text(), false));
    }

    private void showSettings() {
        LinearLayout area = column();
        area.setPadding(dp(16), dp(5), dp(16), dp(12));
        AlertDialog modal = modal("Trip settings", area);
        android.widget.Switch simulator = toggle("Sim mode", simEnabled, area);
        simulator.setOnCheckedChangeListener((button, checked) -> {
            modal.dismiss();
            setSimulation(checked);
            if (checked) showSimulationControls();
        });
        if (simEnabled) area.addView(control("Simulation controls", v -> {
            modal.dismiss();
            showSimulationControls();
        }));
        android.widget.Switch appearance = toggle("Dark mode", darkMode, area);
        appearance.setOnCheckedChangeListener((button, checked) -> {
            int scroll = listScroll.getScrollY();
            darkMode = checked;
            preferences.edit().putBoolean("darkMode", checked).apply();
            modal.dismiss();
            applyAppearance();
            renderLayout();
            refresh(true);
            listScroll.post(() -> {
                updatingCards = true;
                listScroll.scrollTo(0, scroll);
                updatingCards = false;
                if (map.isFramingStops()) frameVisibleStops();
            });
        });
        gap(area, 6);
        area.addView(text("2020 Chevrolet Bolt EV · 60 kWh · 50 kW DC", 16, palette.text(), true));
        gap(area, 6);
        android.widget.Switch adapter = toggle("GM / Tesla-approved NACS DC adapter", engine.adapter, area);
        adapter.setOnCheckedChangeListener((button, checked) -> {
            engine.adapter = checked;
            preferences.edit().putBoolean("adapter", checked).apply();
            refresh(true);
        });
        android.widget.Switch voice = toggle("Voice guidance", voiceEnabled, area);
        voice.setOnCheckedChangeListener((button, checked) -> {
            voiceEnabled = checked;
            preferences.edit().putBoolean("voice", checked).apply();
            if (!checked && speech != null) speech.stop();
        });
        if (!offlineVoice) area.addView(text("An installed English offline voice is needed for spoken turns.", 13, palette.muted(), false));
        if (!southbound) {
            android.widget.Switch preview = toggle("Preview Friday using a 4:30 PM WA crossing", planEnabled, area);
            preview.setOnCheckedChangeListener((button, checked) -> {
                planEnabled = checked;
                preferences.edit().putBoolean("plan", checked).apply();
                refresh(true);
            });
        }
        area.addView(control("Border route · " + (usePacific ? "Pacific Highway" : "Peace Arch"), v -> {
            new AlertDialog.Builder(themedContext).setTitle("Choose before reaching Blaine")
                    .setSingleChoiceItems(new String[]{"Peace Arch (I-5 / BC 99)", "Pacific Highway (SR 543 / BC 15)"},
                            usePacific ? 1 : 0, (dialog, which) -> {
                                switchCrossing(which == 1);
                                dialog.dismiss();
                                modal.dismiss();
                            }).setNegativeButton("Cancel", null).show();
        }));
        area.addView(control("Border delay in ETA · " + engine.borderDelay + " min", v -> {
            String[] labels = {"0 minutes", "15 minutes", "30 minutes", "45 minutes", "60 minutes", "90 minutes"};
            int[] values = {0, 15, 30, 45, 60, 90};
            new AlertDialog.Builder(themedContext).setTitle("Add a border wait estimate")
                    .setItems(labels, (dialog, which) -> {
                        engine.borderDelay = values[which];
                        preferences.edit().putInt("borderDelay", values[which]).apply();
                        ((TextView) v).setText("Border delay in ETA · " + values[which] + " min");
                        refresh(true);
                    }).show();
        }));
        area.addView(control(southbound ? "Live U.S. border waits" : "Live Canada border waits",
                v -> openLink(southbound ? CBP : CBSA)));
        area.addView(control("Washington traffic and border cameras", v -> openLink(WSDOT)));
        area.addView(control("B.C. highway conditions · DriveBC", v -> openLink(DRIVE_BC)));
        gap(area, 5);
        area.addView(text("Offline pack dated " + engine.data.date + ". Hours are published schedules and may change. "
                + "Routing follows two bundled corridors and stop approaches. GPS stays on this phone.", 13, palette.muted(), false));
        area.addView(control("Map data · OpenStreetMap", v -> openLink("https://www.openstreetmap.org/copyright")));
        modal.setButton(AlertDialog.BUTTON_NEGATIVE, "Done", (d, w) -> {});
        modal.show();
    }

    private android.widget.Switch toggle(String title, boolean enabled, LinearLayout area) {
        android.widget.Switch item = new android.widget.Switch(themedContext);
        item.setText(title);
        item.setTextColor(palette.text());
        item.setTextSize(14);
        item.setMinHeight(dp(49));
        item.setChecked(enabled);
        area.addView(item, new LinearLayout.LayoutParams(-1, -2));
        return item;
    }

    private void setSimulation(boolean enabled) {
        if (enabled == simEnabled) return;
        if (enabled) {
            saveProgress();
            realSouthbound = southbound;
            realPacific = usePacific;
        } else {
            southbound = realSouthbound;
            usePacific = realPacific;
        }
        simEnabled = enabled;
        reverseFixes = 0;
        sim.reset();
        closeExitOffer();
        createEngine();
        if (enabled) {
            simMeters = engine.progress;
            simLastTick = SystemClock.elapsedRealtime();
            updateSimulation(true);
        } else {
            engine.clearFix();
            startLocation();
            try {
                Location last = hasGpsPermission() ? locations.getLastKnownLocation(LocationManager.GPS_PROVIDER) : null;
                if (last != null) engine.accept(last);
            } catch (SecurityException ignored) {}
        }
        map.setSimulation(enabled, position -> { simMeters = position; updateSimulation(true); },
                this::showSimulationControls, this::setSimulationDirection);
        map.setOverview(false);
        resetListScroll();
        refresh(true);
    }

    private void showSimulationControls() {
        LinearLayout area = column();
        area.setPadding(dp(20), dp(8), dp(20), dp(8));
        area.addView(text("Tap the marker for speed. Drag it to move. Hold and drag to set direction.", 15, palette.text(), false));
        TextView speedLabel = text("", 16, palette.text(), true);
        area.addView(speedLabel);
        android.widget.SeekBar speed = new android.widget.SeekBar(themedContext);
        speed.setMax(85);
        speed.setProgress(simSpeed);
        speedLabel.setText("Speed " + simSpeed + " mph");
        speed.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(android.widget.SeekBar bar, int value, boolean fromUser) {
                simSpeed = value;
                speedLabel.setText("Speed " + value + " mph");
                simLastTick = SystemClock.elapsedRealtime();
                refresh(true);
            }
            public void onStartTrackingTouch(android.widget.SeekBar bar) {}
            public void onStopTrackingTouch(android.widget.SeekBar bar) {}
        });
        area.addView(speed);
        AlertDialog dialog = modal("Sim mode", area);
        area.addView(control("Turn around", v -> {
            Point position = engine.data.main.pointAt(simMeters);
            changeDirection(!southbound, null);
            Match match = engine.data.main.match(position.lat(), position.lon(), Double.NaN,
                    Double.NaN, 0, engine.data.main.length() + 1);
            simMeters = match.meters();
            simLastTick = SystemClock.elapsedRealtime();
            updateSimulation(true);
            dialog.dismiss();
            showSimulationControls();
        }));
        dialog.setButton(AlertDialog.BUTTON_NEGATIVE, "Close", (d, w) -> {});
        dialog.setButton(AlertDialog.BUTTON_NEUTRAL, "Exit Sim", (d, w) -> setSimulation(false));
        dialog.show();
    }

    /** In Sim mode, offers to take the selected stop's exit within its last 30 seconds of approach. */
    private void updateExitOffer() {
        double speed = simSpeed * 1609.344 / 3600;
        if (exitOffer != null && exitOffer.isShowing()) {
            if (!simEnabled || engine.selected != exitOfferStop || !sim.exitStillAhead(exitOfferStop, simMeters)) {
                closeExitOffer();
            } else {
                exitOfferText.setText(exitOfferMessage(exitOfferStop, speed));
            }
            return;
        }
        if (!simEnabled || !sim.shouldOfferExit(engine.selected, engine.phase, simMeters, speed)) return;
        Stop stop = engine.selected;
        sim.offered = stop;
        exitOfferStop = stop;
        LinearLayout area = column();
        area.setPadding(dp(20), dp(8), dp(20), dp(8));
        exitOfferText = text(exitOfferMessage(stop, speed), 16, palette.text(), false);
        area.addView(exitOfferText);
        exitOffer = modal("Take the exit?", area);
        exitOffer.setButton(AlertDialog.BUTTON_POSITIVE, "Take exit", (d, w) -> {
            if (engine.selected == stop && sim.exitStillAhead(stop, simMeters)) sim.takeExit(stop);
            refresh(true);
        });
        exitOffer.setButton(AlertDialog.BUTTON_NEGATIVE, "Stay on route", (d, w) -> {});
        exitOffer.show();
    }

    private String exitOfferMessage(Stop stop, double speed) {
        long seconds = Math.max(0, Math.round(SimDrive.secondsToExit(stop, simMeters, speed)));
        return "The exit for " + stop.name + " is in " + seconds + " s. Take it in the simulation?";
    }

    private void closeExitOffer() {
        if (exitOffer != null && exitOffer.isShowing()) exitOffer.dismiss();
        exitOffer = null;
        exitOfferStop = null;
    }

    private void setSimulationDirection(double heading) {
        if (!simEnabled) return;
        Point here = engine.data.main.pointAt(simMeters);
        Point ahead = engine.data.main.pointAt(Math.min(engine.data.main.length(), simMeters + 80));
        if (simMeters + 80 > engine.data.main.length()) {
            here = engine.data.main.pointAt(Math.max(0, simMeters - 80));
            ahead = engine.data.main.pointAt(simMeters);
        }
        Location from = new Location("simulation"), to = new Location("simulation");
        from.setLatitude(here.lat());
        from.setLongitude(here.lon());
        to.setLatitude(ahead.lat());
        to.setLongitude(ahead.lon());
        double difference = Math.abs((heading - from.bearingTo(to) + 540) % 360 - 180);
        if (difference > 90) {
            Point position = engine.data.main.pointAt(simMeters);
            changeDirection(!southbound, null);
            Match match = engine.data.main.match(position.lat(), position.lon(), Double.NaN,
                    Double.NaN, 0, engine.data.main.length() + 1);
            simMeters = match.meters();
            updateSimulation(true);
        }
    }

    private void updateSimulation(boolean moved) {
        if (!simEnabled || engine == null) return;
        engine.simulationSpeed = simSpeed * 1609.344 / 3600;
        if (moved) {
            sim.reset();
            closeExitOffer();
        }
        Route route = sim.route(engine.data);
        double along = sim.along(simMeters);
        Point point = route.pointAt(along);
        Point ahead = route.pointAt(Math.min(route.length(), along + 30));
        float[] distance = new float[1];
        Location.distanceBetween(point.lat(), point.lon(), ahead.lat(), ahead.lon(), distance);
        Location synthetic = new Location("simulation");
        synthetic.setLatitude(point.lat());
        synthetic.setLongitude(point.lon());
        synthetic.setAccuracy(4);
        synthetic.setTime(System.currentTimeMillis());
        synthetic.setElapsedRealtimeNanos(SystemClock.elapsedRealtimeNanos());
        synthetic.setSpeed(sim.parked() ? 0 : (float) (simSpeed * 1609.344 / 3600));
        if (distance[0] > 1) {
            Location next = new Location("simulation");
            next.setLatitude(ahead.lat());
            next.setLongitude(ahead.lon());
            synthetic.setBearing(synthetic.bearingTo(next));
        }
        if (moved) {
            engine.cancelStop();
            engine.clearFix();
            engine.progress = simMeters;
            engine.ensureRequiredStop();
        }
        engine.accept(synthetic);
        if (moved) {
            simLastTick = SystemClock.elapsedRealtime();
            resetListScroll();
        }
        refresh(true);
    }

    private void detectReverse(Location location) {
        if (!location.hasAccuracy() || location.getAccuracy() > 70 || !location.hasBearing()
                || location.getSpeed() < 4 || engine.phase != Phase.MAIN) {
            reverseFixes = 0;
            return;
        }
        Match current = engine.data.main.match(location.getLatitude(), location.getLongitude(),
                Double.NaN, Double.NaN, 0, engine.data.main.length() + 1);
        double delta = Math.abs((location.getBearing() - current.bearing() + 540) % 360 - 180);
        if (current.error() > Math.max(60, location.getAccuracy() * 1.5) || delta < 130) {
            reverseFixes = 0;
            return;
        }
        if (reverseFixes++ == 0) reverseStarted = SystemClock.elapsedRealtime();
        if (reverseFixes >= 3 && SystemClock.elapsedRealtime() - reverseStarted >= 3000) {
            RoutePair other = southbound ? northTrips : southTrips;
            TripData alternate = usePacific ? other.pacificHighway() : other.peaceArch();
            Match match = alternate.main.match(location.getLatitude(), location.getLongitude(),
                    location.getBearing(), Double.NaN, 0, alternate.main.length() + 1);
            double angle = Math.abs((location.getBearing() - match.bearing() + 540) % 360 - 180);
            if (match.error() < 120 && angle < 60) changeDirection(!southbound, location);
            reverseFixes = 0;
        }
    }

    private void changeDirection(boolean nextSouthbound, Location location) {
        saveProgress();
        southbound = nextSouthbound;
        if (!simEnabled) preferences.edit().putBoolean("southbound", southbound).apply();
        usePacific = preferredCrossing();
        areaIndex = 0;
        createEngine();
        engine.cancelStop();
        if (location != null) engine.accept(location);
        else if (!simEnabled) engine.ensureRequiredStop();
        resetListScroll();
        map.setOverview(false);
        refresh(true);
    }

    private boolean preferredCrossing() {
        return preferences.getBoolean(southbound ? "south.pacific" : "pacific", false);
    }

    private void chooseDirection() {
        new AlertDialog.Builder(themedContext).setTitle("Trip direction")
                .setSingleChoiceItems(new String[]{"Vancouver, WA to Whistler Blackcomb", "Whistler Blackcomb to Vancouver, WA"},
                        southbound ? 1 : 0, (dialog, which) -> {
                            dialog.dismiss();
                            boolean nextSouthbound = which == 1;
                            if (nextSouthbound == southbound) return;
                            Location last = engine.fresh() ? engine.fix : null;
                            saveProgress();
                            southbound = nextSouthbound;
                            if (!simEnabled) preferences.edit().putBoolean("southbound", southbound).apply();
                            usePacific = preferredCrossing();
                            areaIndex = 0;
                            createEngine();
                            if (simEnabled && last != null) {
                                Match match = engine.data.main.match(last.getLatitude(), last.getLongitude(),
                                        Double.NaN, Double.NaN, 0, engine.data.main.length() + 1);
                                simMeters = match.meters();
                                updateSimulation(true);
                            } else if (last != null) engine.accept(last);
                            resetListScroll();
                            map.setOverview(true);
                            refresh(true);
                        }).setNegativeButton("Cancel", null).show();
    }

    private void chooseArea() {
        new AlertDialog.Builder(themedContext).setTitle("Stops by area")
                .setSingleChoiceItems(AREAS, areaIndex, (dialog, which) -> {
                    dialog.dismiss();
                    areaIndex = which;
                    map.setOverview(false);
                    resetListScroll();
                    refresh(true);
                    if (areaIndex != 0) listScroll.postOnAnimation(this::frameVisibleStops);
                }).setNegativeButton("Cancel", null).show();
    }

    private boolean inSelectedArea(Stop stop) {
        if (areaIndex == 0) return true;
        int index = 1;
        for (double upper : AREA_LIMITS) {
            if (stop.point.lat() < upper) break;
            index++;
        }
        return areaIndex == index;
    }

    private void switchCrossing(boolean alternate) {
        if (alternate == usePacific) return;
        Location last = engine.fresh() ? engine.fix : null;
        saveProgress();
        usePacific = alternate;
        if (!simEnabled) preferences.edit().putBoolean(southbound ? "south.pacific" : "pacific", usePacific).apply();
        createEngine();
        if (simEnabled && last != null) {
            Match match = engine.data.main.match(last.getLatitude(), last.getLongitude(), Double.NaN,
                    Double.NaN, 0, engine.data.main.length() + 1);
            simMeters = match.meters();
            updateSimulation(true);
        } else if (last != null) engine.accept(last);
        map.setOverview(false);
        refresh(true);
    }

    private AlertDialog modal(String title, LinearLayout content) {
        ScrollView holder = new ScrollView(themedContext);
        holder.addView(content);
        return new AlertDialog.Builder(themedContext).setTitle(title).setView(holder).create();
    }

    private void configureSpeech(int result) {
        if (result != TextToSpeech.SUCCESS || speech == null || speech.getVoices() == null) return;
        Voice voice = speech.getVoices().stream()
                .filter(v -> "en".equals(v.getLocale().getLanguage()) && !v.isNetworkConnectionRequired())
                .filter(v -> v.getFeatures() != null
                        && !v.getFeatures().contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED))
                .min(Comparator.comparing((Voice v) -> !Locale.US.equals(v.getLocale()))
                        .thenComparing(Comparator.comparingInt(Voice::getQuality).reversed())).orElse(null);
        if (voice == null || speech.setVoice(voice) != TextToSpeech.SUCCESS) return;
        speech.setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build());
        offlineVoice = true;
    }

    private void maybeSpeak(Cue cue) {
        if (!voiceEnabled || !offlineVoice || !foreground || cue.distance() > 1100 || engine.fix.getSpeed() < 2) return;
        int stage = cue.distance() <= 115 ? 2 : cue.distance() >= 300 ? 1 : 0;
        String key = cue.section() + cue.step().meters() + cue.step().instruction() + stage;
        if (stage == 0 || key.equals(lastSpoken)) return;
        lastSpoken = key;
        String distance = engine.data.inBritishColumbia(engine.progress)
                ? Math.round(cue.distance() / 50) * 50 + " meters" : Math.round(cue.distance() * 3.28084 / 100) * 100 + " feet";
        String prefix = stage == 1 ? "In " + distance + ", " : "";
        speech.speak(prefix + cue.step().instruction(), TextToSpeech.QUEUE_FLUSH, null, key);
    }

    private String etaText(Option option) {
        return DATE_CLOCK.format(option.stop().local(option.eta())) + (option.stop().bc ? " BC" : " WA");
    }

    private String shortDistance(double meters, boolean km) {
        if (km) {
            if (meters < 1000) return Math.round(meters / 10) * 10 + " m";
            return String.format(Locale.US, meters < 10_000 ? "%.1f km" : "%.0f km", meters / 1000);
        }
        if (meters < 160) return Math.round(meters * 3.28084 / 10) * 10 + " ft";
        return String.format(Locale.US, meters < 16_093 ? "%.1f mi" : "%.0f mi", meters / 1609.344);
    }

    private String detourText(Option option) {
        long seconds = option.detourSeconds();
        return seconds == 0 ? "0 min" : seconds < 60 ? "+<1 min" : "+" + minutes(seconds);
    }

    private String minutes(long seconds) {
        long minutes = (seconds + 30) / 60;
        if (minutes < 1) return "<1 min";
        if (minutes < 60) return minutes + " min";
        return minutes / 60 + " hr " + minutes % 60 + " min";
    }

    private void requestGps() {
        if (!hasGpsPermission()) {
            requestPermissions(new String[]{Manifest.permission.ACCESS_COARSE_LOCATION,
                    Manifest.permission.ACCESS_FINE_LOCATION}, 24);
        } else if (!locations.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
            startActivity(new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS));
        } else {
            new AlertDialog.Builder(themedContext).setTitle("Waiting for a GPS fix")
                    .setMessage("Give the phone a clear view of the sky. Check that RoadTrip has precise location access.")
                    .setNeutralButton("App permissions", (d, w) -> startActivity(
                            new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName()))))
                    .setPositiveButton("OK", null).show();
        }
    }

    private boolean hasGpsPermission() {
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    private void startLocation() {
        if (listening || !hasGpsPermission() || engine == null) return;
        try {
            locations.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000, 0, this, Looper.getMainLooper());
            listening = true;
            Location last = locations.getLastKnownLocation(LocationManager.GPS_PROVIDER);
            if (last != null) onLocationChanged(last);
        } catch (SecurityException | IllegalArgumentException error) {
            android.util.Log.w("RoadTrip", "GPS unavailable", error);
        }
    }

    @Override public void onLocationChanged(Location location) {
        if (engine == null || simEnabled) return;
        detectReverse(location);
        Stop oldStop = engine.selected;
        Phase oldPhase = engine.phase;
        engine.accept(location);
        if (oldStop != engine.selected || oldPhase != engine.phase) saveProgress();
        refresh(false);
    }

    @Override public void onProviderEnabled(String provider) { refresh(true); }
    @Override public void onProviderDisabled(String provider) {
        if (engine != null && !simEnabled) engine.clearFix();
        refresh(true);
    }
    @Override public void onStatusChanged(String provider, int status, Bundle extras) {}

    @Override public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code, permissions, results);
        if (code == 24) {
            startLocation();
            refresh(true);
        }
    }

    @Override protected void onResume() {
        super.onResume();
        foreground = true;
        simLastTick = SystemClock.elapsedRealtime();
        handler.post(tick);
        startLocation();
    }

    @Override protected void onPause() {
        foreground = false;
        handler.removeCallbacks(tick);
        locations.removeUpdates(this);
        listening = false;
        if (speech != null) speech.stop();
        saveProgress();
        super.onPause();
    }

    @Override protected void onDestroy() {
        closeExitOffer();
        if (speech != null) speech.shutdown();
        super.onDestroy();
    }

    @Override public void onConfigurationChanged(Configuration next) {
        super.onConfigurationChanged(next);
        if (engine != null) {
            renderLayout();
            refresh(true);
        }
    }

    private void openLink(String url) {
        try {
            Intent intent = new Intent(url.startsWith("tel:") ? Intent.ACTION_DIAL : Intent.ACTION_VIEW, Uri.parse(url));
            startActivity(intent);
        } catch (android.content.ActivityNotFoundException error) {
            android.widget.Toast.makeText(this, "No app can open this link", android.widget.Toast.LENGTH_SHORT).show();
        }
    }

    private TextView control(String label, View.OnClickListener click) {
        TextView button = text(label, 14, palette.text(), true);
        button.setGravity(Gravity.CENTER);
        button.setMinimumHeight(dp(48));
        button.setMinWidth(dp(48));
        button.setPadding(dp(9), 0, dp(9), 0);
        button.setBackground(touchBackground(palette.panel(), 8));
        button.setFocusable(true);
        button.setOnClickListener(click);
        button.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View host,
                    android.view.accessibility.AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName(android.widget.Button.class.getName());
            }
        });
        return button;
    }

    private RippleDrawable touchBackground(int color, int radius) {
        GradientDrawable fill = new GradientDrawable();
        fill.setColor(color);
        fill.setCornerRadius(dp(radius));
        return new RippleDrawable(ColorStateList.valueOf(palette.ripple()), fill, null);
    }

    private TextView text(String content, float sp, int color, boolean strong) {
        TextView view = new TextView(this);
        view.setText(content);
        view.setTextSize(sp);
        view.setTextColor(color);
        view.setTypeface(Typeface.create(strong ? "sans-serif-medium" : "sans-serif", Typeface.NORMAL));
        return view;
    }

    private LinearLayout column() {
        LinearLayout result = new LinearLayout(this);
        result.setOrientation(LinearLayout.VERTICAL);
        return result;
    }

    private LinearLayout row() {
        LinearLayout result = new LinearLayout(this);
        result.setOrientation(LinearLayout.HORIZONTAL);
        result.setGravity(Gravity.CENTER_VERTICAL);
        return result;
    }

    private LinearLayout.LayoutParams weightedWidth() {
        return new LinearLayout.LayoutParams(0, -2, 1);
    }

    private void line(LinearLayout parent) {
        View rule = new View(this);
        rule.setBackgroundColor(palette.divider());
        parent.addView(rule, new LinearLayout.LayoutParams(-1, dp(1)));
    }

    private void gap(LinearLayout parent, int height) {
        parent.addView(new View(this), new LinearLayout.LayoutParams(1, dp(height)));
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
