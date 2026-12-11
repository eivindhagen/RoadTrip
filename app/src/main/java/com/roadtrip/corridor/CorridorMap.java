package com.roadtrip.corridor;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PointF;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.animation.AnimationUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static com.roadtrip.corridor.TripData.*;

final class CorridorMap extends View {
    private static final long STOP_CAMERA_DURATION_MS = 250;
    /** Invisible border, as a fraction of each side, that the position and next stop stay inside. */
    static final float FOLLOW_BORDER = 0.10f;
    /** Follow mode keeps the position in the bottom third, inside the border, leaving room ahead. */
    static final float FOLLOW_ANCHOR = 0.76f;
    /** Time constant for easing follow-mode zoom so it never jumps when the next stop changes. */
    private static final double FOLLOW_EASE_MS = 80;
    private record Camera(double lat, double lon, double heading, float scale, float anchorY) {}
    private record Palette(int land, int road, int localRoad, int route, int secondaryRoute,
                           int service, int label, int coastline, int position) {}
    private static final Palette LIGHT = new Palette(0xffe5eeea, 0xff879c96, 0xffaabbb5, 0xff00705d,
            0xff608d81, 0xff925200, 0xff173930, 0xff6b9eac, 0xff1b5dcc);
    private static final Palette DARK = new Palette(0xff183031, 0xff4d6a69, 0xff395453, 0xff8ae1cd,
            0xff4d7e78, 0xffffc670, 0xffdaede8, 0xff5b7c8c, 0xff8ab9ff);
    private static final String[] CITIES = {"Vancouver WA", "Longview", "Centralia", "Olympia", "Tacoma",
            "Seattle", "Everett", "Mount Vernon", "Bellingham", "Surrey", "Vancouver BC", "Squamish", "Whistler"};
    private static final double[][] CITY_POINTS = {{45.6387,-122.6727},{46.138,-122.938},{46.716,-122.954},
            {47.04,-122.90},{47.247,-122.45},{47.61,-122.357},{47.977,-122.219},{48.421,-122.337},
            {48.752,-122.493},{49.098,-122.799},{49.278,-123.136},{49.709,-123.15},{50.119,-122.947}};

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final float density;
    private final DashPathEffect returnDashes;
    private final Typeface labelFont = Typeface.create("sans-serif-medium", Typeface.NORMAL);
    private final RectF[] placeBounds = new RectF[CITIES.length + 1];
    private int placeCount;
    record Marker(Point point, int color) {}
    private List<Marker> markers = Collections.emptyList();
    private List<Marker> framedMarkers = Collections.emptyList();
    private TripEngine engine;
    private Marker nextStop;
    private String simulationLabel = "Sim";
    private boolean overview, browsing, multiTouch, simulation, draggingPosition;
    private java.util.function.DoubleConsumer simulationPosition, simulationDirection;
    private Runnable simulationTap;
    private boolean markerMoved, choosingDirection;
    private float markerDownX, markerDownY, directionX, directionY;
    private final Runnable beginDirection = () -> {
        if (draggingPosition && !markerMoved) {
            choosingDirection = true;
            performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
            invalidate();
        }
    };
    private Camera stopCameraStart, stopCameraTarget;
    private long stopCameraStartedAt;
    private boolean keepCurrentDuringTransition;
    private float cameraAnchorY = FOLLOW_ANCHOR;
    private boolean followedLastFrame;
    private long lastFollowFrame;
    private Palette palette = LIGHT;
    private Runnable viewportListener, manualViewportListener;
    private Camera reportedCamera;
    private boolean reportPending;
    private float controlWidth, controlHeight;
    private final Runnable reportManualViewport = () -> {
        reportPending = false;
        if (browsing && manualViewportListener != null) manualViewportListener.run();
    };
    private final GestureDetector dragDetector;
    private final ScaleGestureDetector scaleDetector;
    private int zoom = 1;
    private double centerLat, centerLon, eastScale, cos, sin;
    private float originX, originY, pixelsPerMeter;

    CorridorMap(Context context) {
        super(context);
        density = getResources().getDisplayMetrics().density;
        returnDashes = new DashPathEffect(new float[]{dp(5), dp(5)}, 0);
        for (int i = 0; i < placeBounds.length; i++) placeBounds[i] = new RectF();
        setContentDescription("Offline road map. Drag to pan or pinch to zoom.");
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
        dragDetector = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent event) {
                return true;
            }

            @Override public boolean onScroll(MotionEvent start, MotionEvent current, float dx, float dy) {
                if (multiTouch || !beginBrowsing()) return false;
                offsetCenter(dx, dy);
                invalidate();
                return true;
            }
        });
        dragDetector.setIsLongpressEnabled(false);
        scaleDetector = new ScaleGestureDetector(context, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            private float previousX, previousY;

            @Override public boolean onScaleBegin(ScaleGestureDetector scale) {
                previousX = scale.getFocusX();
                previousY = scale.getFocusY();
                return beginBrowsing();
            }

            @Override public boolean onScale(ScaleGestureDetector scale) {
                float x = scale.getFocusX(), y = scale.getFocusY();
                offsetCenter(previousX - x, previousY - y);
                previousX = x;
                previousY = y;
                float oldScale = pixelsPerMeter;
                pixelsPerMeter = (float) clamp(oldScale * scale.getScaleFactor(), 0.00035, dp(0.5f));
                float ratio = pixelsPerMeter / oldScale - 1;
                offsetCenter((x - originX) * ratio, (y - originY) * ratio);
                invalidate();
                return true;
            }
        });
        scaleDetector.setQuickScaleEnabled(false);
    }

    void update(TripEngine engine, List<Marker> markers) {
        this.engine = engine;
        this.markers = markers;
        invalidate();
    }

    void setSimulationLabel(String label) {
        if (label.equals(simulationLabel)) return;
        simulationLabel = label;
        invalidate();
    }

    void setNextStop(Marker marker) {
        nextStop = marker;
        invalidate();
    }

    boolean isOverview() {
        return overview;
    }

    boolean isExploring() {
        return browsing || isFramingStops();
    }

    boolean isBrowsing() {
        return browsing;
    }

    boolean containsStop(Stop stop) {
        return visible(stop.point, 6);
    }

    boolean isFramingStops() {
        return !framedMarkers.isEmpty();
    }

    void frameStops(List<Marker> visible) {
        if (visible.isEmpty()) {
            if (isFramingStops()) setOverview(false);
            return;
        }
        if (isFramingStops() && framedMarkers.equals(visible)) return;
        framedMarkers = visible;
        overview = false;
        browsing = false;
        viewportChanged();
    }

    void setDarkMode(boolean darkMode) {
        palette = darkMode ? DARK : LIGHT;
        invalidate();
    }

    void setViewportListener(Runnable listener) {
        viewportListener = listener;
    }

    void setManualViewportListener(Runnable listener) {
        manualViewportListener = listener;
        reportedCamera = null;
    }

    void setControlSize(int width, int height) {
        controlWidth = width;
        controlHeight = height;
        invalidate();
    }

    void setOverview(boolean overview) {
        this.overview = overview;
        browsing = false;
        framedMarkers = Collections.emptyList();
        stopCameraTarget = null;
        reportedCamera = null;
        viewportChanged();
    }

    void toggleZoom() {
        if (overview) {
            setOverview(false);
        } else if (beginBrowsing()) {
            float currentWidth = pixelsPerMeter;
            pixelsPerMeter = zoom == 0 ? currentWidth * 2 : currentWidth / 2;
            zoom = zoom == 0 ? 1 : 0;
            invalidate();
        }
    }

    boolean isDraggingSimulationMarker() {
        return draggingPosition;
    }

    void setSimulation(boolean enabled, java.util.function.DoubleConsumer onPosition,
                       Runnable onTap, java.util.function.DoubleConsumer onDirection) {
        simulation = enabled;
        simulationPosition = onPosition;
        simulationTap = onTap;
        simulationDirection = onDirection;
        if (!enabled) cancelMarkerGesture();
        invalidate();
    }

    private void cancelMarkerGesture() {
        removeCallbacks(beginDirection);
        draggingPosition = false;
        choosingDirection = false;
        invalidate();
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        if (simulation && engine != null && action == MotionEvent.ACTION_DOWN && engine.fresh()) {
            draggingPosition = Math.hypot(event.getX() - x(engine.fix.getLatitude(), engine.fix.getLongitude()),
                    event.getY() - y(engine.fix.getLatitude(), engine.fix.getLongitude())) < dp(28);
            if (draggingPosition) {
                markerDownX = directionX = event.getX();
                markerDownY = directionY = event.getY();
                markerMoved = choosingDirection = false;
                postDelayed(beginDirection, ViewConfiguration.getLongPressTimeout());
                return true;
            }
        }
        if (draggingPosition) {
            if (event.getPointerCount() > 1 || action == MotionEvent.ACTION_CANCEL) {
                cancelMarkerGesture();
                return true;
            }
            float x = event.getX(), y = event.getY();
            if (action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_UP) {
                float delta = (float) Math.hypot(x - markerDownX, y - markerDownY);
                if (delta > ViewConfiguration.get(getContext()).getScaledTouchSlop()) {
                    markerMoved = true;
                    removeCallbacks(beginDirection);
                }
                if (choosingDirection) {
                    directionX = x;
                    directionY = y;
                    invalidate();
                    if (action == MotionEvent.ACTION_UP && delta >= dp(24) && simulationDirection != null) {
                        double screenEast = x - markerDownX;
                        double screenNorth = markerDownY - y;
                        double east = screenEast * cos + screenNorth * sin;
                        double north = -screenEast * sin + screenNorth * cos;
                        simulationDirection.accept((Math.toDegrees(Math.atan2(east, north)) + 360) % 360);
                    }
                } else if (markerMoved) {
                    double dx = (x - originX) / pixelsPerMeter;
                    double dy = (originY - y) / pixelsPerMeter;
                    double lat = centerLat + (-dx * sin + dy * cos) / 111195;
                    double lon = centerLon + (dx * cos + dy * sin) / eastScale;
                    Match match = engine.data.main.match(lat, lon, Double.NaN, Double.NaN, 0, engine.data.main.length() + 1);
                    if (match.error() < dp(70) / pixelsPerMeter && simulationPosition != null) simulationPosition.accept(match.meters());
                } else if (action == MotionEvent.ACTION_UP && simulationTap != null) {
                    simulationTap.run();
                }
            }
            if (action == MotionEvent.ACTION_UP) cancelMarkerGesture();
            return true;
        }
        if (action == MotionEvent.ACTION_DOWN) multiTouch = false;
        if (event.getPointerCount() > 1) multiTouch = true;
        scaleDetector.onTouchEvent(event);
        dragDetector.onTouchEvent(event);
        return true;
    }

    private boolean beginBrowsing() {
        if (engine == null || pixelsPerMeter <= 0) return false;
        if (!browsing) {
            framedMarkers = Collections.emptyList();
            stopCameraTarget = null;
            browsing = true;
            reportedCamera = null;
            viewportChanged();
        }
        return true;
    }

    private void viewportChanged() {
        if (viewportListener != null) viewportListener.run();
        invalidate();
    }

    private void offsetCenter(float dx, float dy) {
        centerLon = clamp(centerLon + (dx * cos - dy * sin) / (pixelsPerMeter * eastScale), -180, 180);
        centerLat = clamp(centerLat - (dx * sin + dy * cos) / (pixelsPerMeter * 111195), -85, 85);
        eastScale = 111195 * Math.cos(Math.toRadians(centerLat));
    }

    private float x(double lat, double lon) {
        double east = (lon - centerLon) * eastScale;
        double north = (lat - centerLat) * 111195;
        return originX + (float) ((east * cos - north * sin) * pixelsPerMeter);
    }

    private float y(double lat, double lon) {
        double east = (lon - centerLon) * eastScale;
        double north = (lat - centerLat) * 111195;
        return originY - (float) ((east * sin + north * cos) * pixelsPerMeter);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        canvas.drawColor(palette.land());
        if (engine == null) return;

        Route main = engine.data.main;
        Point current = main.pointAt(engine.progress);
        boolean gps = engine.fresh();
        if (gps) current = new Point(engine.fix.getLatitude(), engine.fix.getLongitude());
        originX = getWidth() * 0.50f;
        // Hold the camera still while the Sim marker is dragged: moving the map under the finger would
        // move the marker again and feed back into the drag.
        boolean holdCamera = draggingPosition && pixelsPerMeter > 0;
        if (holdCamera) {
            // Keep the current camera.
        } else if (isFramingStops()) animateStopCamera(gps ? current : null);
        else if (!browsing) updateCamera(main, current, gps);
        if (!holdCamera) followedLastFrame = !overview && !browsing && !isFramingStops();
        originY = getHeight() * cameraAnchorY;
        if (!holdCamera && gps && isFramingStops() && keepCurrentDuringTransition) keepPositionVisible(current);

        boolean zoomedOut = pixelsPerMeter < dp(0.004f);
        float pad = dp(36);
        double degrees = Math.hypot(getWidth() + pad, getHeight() + pad) / pixelsPerMeter / eastScale;
        for (Road road : engine.data.roads) {
            if (road.maxLat < centerLat - degrees || road.minLat > centerLat + degrees
                    || road.maxLon < centerLon - degrees || road.minLon > centerLon + degrees) continue;
            boolean major = road.kind.equals("motorway") || road.kind.equals("trunk");
            boolean coast = road.kind.equals("coast");
            if (zoomedOut && !major && !coast) continue;
            drawLine(canvas, road.lat, road.lon, 0, road.lat.length,
                    coast ? palette.coastline() : major ? palette.road() : palette.localRoad(), major ? 1.65f : 1.1f);
        }
        drawTrip(canvas, main, current, gps, zoomedOut);
        if (choosingDirection && markerMoved) {
            paint.setColor(palette.position());
            paint.setStrokeWidth(dp(3));
            canvas.drawLine(markerDownX, markerDownY, directionX, directionY, paint);
        }
        notifyManualViewport();
    }

    private void notifyManualViewport() {
        if (!browsing || manualViewportListener == null) return;
        Camera displayed = new Camera(centerLat, centerLon, Math.atan2(sin, cos), pixelsPerMeter, cameraAnchorY);
        if (!displayed.equals(reportedCamera) && !reportPending) {
            reportPending = true;
            reportedCamera = displayed;
            postDelayed(reportManualViewport, 50);
        }
    }

    private void updateCamera(Route main, Point current, boolean gps) {
        if (overview) {
            cameraAnchorY = 0.50f;
            centerLat = (main.lat[0] + main.lat[main.lat.length-1]) / 2;
            centerLon = -122.90;
            pixelsPerMeter = Math.min(getHeight() / 560000f, getWidth() / 116000f);
            sin = 0;
            cos = 1;
        } else {
            centerLat = current.lat();
            centerLon = current.lon();
            boolean branch = engine.phase == TripEngine.Phase.TO_STOP || engine.phase == TripEngine.Phase.RETURN;
            double lookAhead = branch ? 1700 : (zoom == 0 ? 28000 : 12500);
            if (!branch && engine.selected != null && engine.selected.fork - engine.progress < 3000) {
                lookAhead = 4000;
            }
            float targetScale = (float) (getHeight() * 0.79 / lookAhead);
            double heading = 0;
            if (gps && engine.onRoute) {
                if (engine.branchMatch != null) heading = engine.branchMatch.bearing();
                else if (engine.mainMatch != null) heading = engine.mainMatch.bearing();
            }
            cos = Math.cos(Math.toRadians(heading));
            sin = Math.sin(Math.toRadians(heading));
            if (gps && nextStop != null) {
                // Zoom out as needed so the next stop stays inside the border, measured from the
                // position's place in the bottom third of the map.
                Point stop = nextStop.point();
                double scaleEast = 111195 * Math.cos(Math.toRadians(current.lat()));
                double east = (stop.lon() - current.lon()) * scaleEast;
                double north = (stop.lat() - current.lat()) * 111195;
                double screenEast = east * cos - north * sin;
                double screenNorth = east * sin + north * cos;
                targetScale = followScale(targetScale, screenEast, screenNorth, getWidth(), getHeight(), dp(10));
            }
            easeFollowCamera(targetScale);
        }
        eastScale = 111195 * Math.cos(Math.toRadians(centerLat));
    }

    /**
     * Largest scale, up to {@code scale}, that keeps a point {@code screenEast}/{@code screenNorth} meters from
     * the position (in screen axes) inside the follow border, with the position at {@link #FOLLOW_ANCHOR}.
     * {@code dotPadding} keeps the marker dot itself from touching the border.
     */
    static float followScale(float scale, double screenEast, double screenNorth, int width, int height,
                             float dotPadding) {
        double marginX = width * FOLLOW_BORDER + dotPadding;
        double marginY = height * FOLLOW_BORDER + dotPadding;
        double usableX = Math.max(1, width * 0.5 - marginX);
        double usableNorth = Math.max(1, height * FOLLOW_ANCHOR - marginY);
        double usableSouth = Math.max(1, height * (1 - FOLLOW_ANCHOR) - marginY);
        double xScale = usableX / Math.max(1, Math.abs(screenEast));
        double yScale = (screenNorth >= 0 ? usableNorth : usableSouth) / Math.max(1, Math.abs(screenNorth));
        return (float) Math.min(scale, Math.min(xScale, yScale));
    }

    /** Eases zoom and anchor toward the follow-mode target, snapping when follow mode just began. */
    private void easeFollowCamera(float targetScale) {
        long now = AnimationUtils.currentAnimationTimeMillis();
        boolean snap = !followedLastFrame || pixelsPerMeter <= 0 || lastFollowFrame == 0;
        double elapsed = Math.min(250, Math.max(0, now - lastFollowFrame));
        lastFollowFrame = now;
        if (snap) {
            pixelsPerMeter = targetScale;
            cameraAnchorY = FOLLOW_ANCHOR;
            return;
        }
        double blend = 1 - Math.exp(-elapsed / FOLLOW_EASE_MS);
        // Zooming out is quicker, so a newly chosen far stop is not clipped for long.
        if (targetScale < pixelsPerMeter) blend = 1 - Math.exp(-elapsed / (FOLLOW_EASE_MS / 2));
        pixelsPerMeter = (float) Math.exp(interpolate(Math.log(pixelsPerMeter), Math.log(targetScale), blend));
        cameraAnchorY = (float) interpolate(cameraAnchorY, FOLLOW_ANCHOR, blend);
        if (Math.abs(pixelsPerMeter / targetScale - 1) > 0.002 || Math.abs(cameraAnchorY - FOLLOW_ANCHOR) > 0.001) {
            postInvalidateOnAnimation();
        } else {
            pixelsPerMeter = targetScale;
            cameraAnchorY = FOLLOW_ANCHOR;
        }
    }

    private void animateStopCamera(Point current) {
        Camera desired = fitStopsAndPosition(current);
        long now = AnimationUtils.currentAnimationTimeMillis();
        if (stopCameraTarget == null || cameraChanged(stopCameraTarget, desired)) {
            // When browsing has moved the position offscreen, let it glide back into view.
            keepCurrentDuringTransition = current != null && pixelsPerMeter > 0 && visible(current, 10);
            stopCameraStart = pixelsPerMeter > 0
                    ? new Camera(centerLat, centerLon, Math.atan2(sin, cos), pixelsPerMeter, cameraAnchorY)
                    : desired;
            stopCameraTarget = desired;
            stopCameraStartedAt = now;
        }

        Camera start = stopCameraStart, target = stopCameraTarget;
        double time = Math.min(1, (now - stopCameraStartedAt) / (double) STOP_CAMERA_DURATION_MS);
        double fraction = time * time * (3 - 2 * time);
        double headingDelta = Math.IEEEremainder(target.heading() - start.heading(), 2 * Math.PI);
        centerLat = interpolate(start.lat(), target.lat(), fraction);
        centerLon = interpolate(start.lon(), target.lon(), fraction);
        double heading = start.heading() + headingDelta * fraction;
        cos = Math.cos(heading);
        sin = Math.sin(heading);
        eastScale = 111195 * Math.cos(Math.toRadians(centerLat));
        pixelsPerMeter = (float) Math.exp(interpolate(Math.log(start.scale()), Math.log(target.scale()), fraction));
        cameraAnchorY = (float) interpolate(start.anchorY(), target.anchorY(), fraction);
        if (time < 1) postInvalidateOnAnimation();
    }

    private Camera fitStopsAndPosition(Point current) {
        Point anchor = current == null ? framedMarkers.get(0).point() : current;
        double south = anchor.lat(), north = south, west = anchor.lon(), east = west;
        for (Marker marker : framedMarkers) {
            Point point = marker.point();
            south = Math.min(south, point.lat());
            north = Math.max(north, point.lat());
            west = Math.min(west, point.lon());
            east = Math.max(east, point.lon());
        }
        double latitude = (south + north) / 2;
        double localEastScale = 111195 * Math.cos(Math.toRadians(latitude));
        float width = Math.max(getWidth() - dp(94), getWidth() * 0.50f);
        float height = Math.max(getHeight() - dp(116), getHeight() * 0.50f);
        float scale = (float) Math.min(dp(0.06f), Math.min(
                width / Math.max(1, (east - west) * localEastScale),
                height / Math.max(1, (north - south) * 111195)));
        return new Camera(latitude, (west + east) / 2, 0, scale, 0.50f);
    }

    private boolean cameraChanged(Camera before, Camera after) {
        // Ignore subpixel GPS jitter so a steady target can finish animating.
        double shift = Math.hypot(before.lat() - after.lat(),
                (before.lon() - after.lon()) * Math.cos(Math.toRadians(after.lat()))) * 111195;
        return shift * after.scale() > 1 || Math.abs(after.scale() / before.scale() - 1) > 0.003;
    }

    private void keepPositionVisible(Point current) {
        float inset = Math.min(dp(14), Math.min(getWidth(), getHeight()) * 0.25f);
        float x = x(current.lat(), current.lon()), y = y(current.lat(), current.lon());
        float dx = (float) (x - clamp(x, inset, getWidth() - inset));
        float dy = (float) (y - clamp(y, inset, getHeight() - inset));
        if (dx != 0 || dy != 0) offsetCenter(dx, dy);
    }

    private double interpolate(double start, double end, double fraction) {
        return start + (end - start) * fraction;
    }

    private void drawTrip(Canvas canvas, Route main, Point current, boolean gps, boolean zoomedOut) {
        Stop selected = engine.selected;
        if (selected != null) {
            drawRoute(canvas, main, 0, main.length(), palette.secondaryRoute(), 3f);
            if (engine.phase == TripEngine.Phase.MAIN) {
                drawRoute(canvas, main, Math.max(0, engine.progress - 500), selected.fork, palette.route(), 5);
            }
            if (engine.phase == TripEngine.Phase.RETURN) {
                drawRoute(canvas, selected.outbound, 0, selected.outbound.length(), palette.route(), 5);
                drawRoute(canvas, main, selected.rejoin, main.length(), palette.route(), 5);
            } else {
                drawRoute(canvas, selected.inbound, 0, selected.inbound.length(), palette.service(), 5);
                paint.setPathEffect(returnDashes);
                drawRoute(canvas, selected.outbound, 0, selected.outbound.length(), palette.road(), 2);
                paint.setPathEffect(null);
            }
        } else {
            drawRoute(canvas, main, 0, engine.progress, palette.secondaryRoute(), 3);
            drawRoute(canvas, main, Math.max(0, engine.progress - 3), main.length(), palette.route(), zoomedOut ? 3.5f : 5);
        }
        drawPlaceNames(canvas, main);
        if (selected != null && visible(selected.point, 10)) dot(canvas, selected.point, palette.service(), 7);
        drawMarkers(canvas, zoomedOut, gps ? current : null);
        if (!overview && !isExploring() && nextStop != null && visible(nextStop.point(), 0)) {
            markerDot(canvas, x(nextStop.point().lat(), nextStop.point().lon()),
                    y(nextStop.point().lat(), nextStop.point().lon()), nextStop.color(), 6);
        }
        if (gps && visible(current, 10)) {
            float px = x(current.lat(), current.lon()), py = y(current.lat(), current.lon());
            dot(canvas, current, palette.position(), 8);
            paint.setColor(palette.land());
            if (engine.onRoute && !isExploring() && !overview) {
                path.reset();
                path.moveTo(px, py - dp(5));
                path.lineTo(px + dp(4), py + dp(3));
                path.lineTo(px - dp(4), py + dp(3));
                path.close();
                canvas.drawPath(path, paint);
            } else {
                canvas.drawCircle(px, py, dp(3), paint);
            }
            String name = simulation ? simulationLabel : "You";
            paint.setTypeface(labelFont);
            paint.setTextSize(dp(12));
            float nameWidth = paint.measureText(name);
            label(canvas, name, Math.max(dp(4), Math.min(px + dp(12), getWidth() - nameWidth - dp(6))),
                    py < dp(64) ? py + dp(24) : py - dp(11), 12);
        }
        label(canvas, "© OpenStreetMap contributors", dp(8), getHeight() - dp(7), 9);
        drawScale(canvas);
    }

    private void drawPlaceNames(Canvas canvas, Route main) {
        placeCount = 0;
        float size = placeNameSize();
        Point border = main.pointAt(engine.data.border);
        placeName(canvas, "Canada border", border.lat(), border.lon(), size);
        for (int i = CITIES.length - 1; i >= 0; i--) {
            placeName(canvas, CITIES[i], CITY_POINTS[i][0], CITY_POINTS[i][1], size);
        }
    }

    private float placeNameSize() {
        double zoom = Math.log(pixelsPerMeter / dp(0.02f)) / Math.log(2);
        return (float) clamp(15 + 1.6 * zoom, 12, 21);
    }

    private void placeName(Canvas canvas, String name, double lat, double lon, float size) {
        float x = x(lat, lon), y = y(lat, lon);
        if (x < 0 || x > getWidth() || y < dp(12) || y > getHeight() - dp(29)) return;
        float pixels = dp(size);
        paint.setTypeface(labelFont);
        paint.setTextSize(pixels);
        float width = paint.measureText(name);
        float margin = dp(7);
        if (width > getWidth() - margin * 2) return;
        float left = (float) clamp(x + dp(6), margin, getWidth() - width - margin);
        float baseline = Math.max(y, pixels + margin);
        float spacing = dp(3);
        RectF candidate = placeBounds[placeCount];
        candidate.set(left - spacing, baseline - pixels - spacing,
                left + width + spacing, baseline + pixels * 0.25f + spacing);
        if (candidate.right > getWidth() - controlWidth - dp(12)
                && candidate.top < controlHeight + dp(9)) return;
        for (int i = 0; i < placeCount; i++) {
            if (RectF.intersects(candidate, placeBounds[i])) return;
        }
        placeCount++;
        label(canvas, name, left, baseline, size);
    }

    private void drawMarkers(Canvas canvas, boolean zoomedOut, Point current) {
        boolean framing = isFramingStops();
        List<PointF> placed = framing ? new ArrayList<>() : null;
        if (framing && current != null && visible(current, 9)) {
            placed.add(new PointF(x(current.lat(), current.lon()), y(current.lat(), current.lon())));
        }
        for (Marker marker : framing ? framedMarkers : markers) {
            Point point = marker.point();
            if (!visible(point, 9)) continue;
            float x = x(point.lat(), point.lon()), y = y(point.lat(), point.lon());
            if (!framing) {
                markerDot(canvas, x, y, marker.color(), zoomedOut ? 3.5f : 5);
                continue;
            }
            PointF position = placeMarker(x, y, placed);
            placed.add(position);
            if (position.x != x || position.y != y) {
                paint.setColor(palette.label());
                paint.setStrokeWidth(dp(1));
                canvas.drawLine(x, y, position.x, position.y, paint);
            }
            markerDot(canvas, position.x, position.y, marker.color(), 6);
        }
    }

    private PointF placeMarker(float x, float y, List<PointF> placed) {
        float spacing = dp(19);
        for (int i = 0; i <= placed.size() * 8; i++) {
            double angle = (i - 1) * Math.PI / 4;
            float radius = i == 0 ? 0 : ((i - 1) / 8 + 1) * spacing;
            float px = (float) (x + Math.cos(angle) * radius);
            float py = (float) (y + Math.sin(angle) * radius);
            if (px < dp(10) || px > getWidth() - dp(10) || py < dp(10) || py > getHeight() - dp(10)) continue;
            boolean occupied = false;
            for (PointF other : placed) {
                if (Math.hypot(other.x - px, other.y - py) < spacing - 1) {
                    occupied = true;
                    break;
                }
            }
            if (!occupied) return new PointF(px, py);
        }
        return new PointF(x, y);
    }

    private void markerDot(Canvas canvas, float x, float y, int color, float radius) {
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(palette.land());
        canvas.drawCircle(x, y, dp(radius + 2), paint);
        paint.setColor(palette.label());
        canvas.drawCircle(x, y, dp(radius + 0.75f), paint);
        paint.setColor(color);
        canvas.drawCircle(x, y, dp(radius), paint);
    }

    private void drawScale(Canvas canvas) {
        double targetMeters = dp(60) / pixelsPerMeter;
        double unit = Math.pow(10, Math.floor(Math.log10(targetMeters)));
        int meters = (int) ((targetMeters >= 5 * unit ? 5 : targetMeters >= 2 * unit ? 2 : 1) * unit);
        float width = pixelsPerMeter * meters;
        float y = getHeight() - dp(27);
        float right = getWidth() - dp(14);
        paint.setColor(palette.label());
        paint.setStrokeWidth(dp(1));
        canvas.drawLine(right - width, y, right, y, paint);
        label(canvas, meters >= 1000 ? (meters / 1000) + " km" : meters + " m", right - width, y - dp(4), 9);
    }

    private boolean visible(Point p, float padding) {
        float px = x(p.lat(), p.lon()), py = y(p.lat(), p.lon());
        return px >= dp(padding) && px <= getWidth() - dp(padding)
                && py >= dp(padding) && py <= getHeight() - dp(padding);
    }

    private void dot(Canvas canvas, Point p, int color, float radius) {
        float px = x(p.lat(), p.lon()), py = y(p.lat(), p.lon());
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(palette.land());
        canvas.drawCircle(px, py, dp(radius + 2), paint);
        paint.setColor(color);
        canvas.drawCircle(px, py, dp(radius), paint);
    }

    private void drawRoute(Canvas canvas, Route route, double from, double to, int color, float stroke) {
        if (from > to) return;
        int start = route.index(from);
        int end = Math.min(route.lat.length, route.index(to) + 2);
        drawLine(canvas, route.lat, route.lon, start, end, color, stroke);
    }

    private void drawLine(Canvas canvas, double[] lat, double[] lon, int start, int end, int color, float stroke) {
        if (end - start < 2) return;
        path.reset();
        path.moveTo(x(lat[start], lon[start]), y(lat[start], lon[start]));
        for (int i = start + 1; i < end; i++) path.lineTo(x(lat[i], lon[i]), y(lat[i], lon[i]));
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
        paint.setStrokeWidth(dp(stroke));
        paint.setColor(color);
        canvas.drawPath(path, paint);
        paint.setStyle(Paint.Style.FILL);
    }

    private void label(Canvas canvas, String text, float x, float y, float size) {
        paint.setTypeface(labelFont);
        paint.setTextSize(dp(size));
        paint.setStrokeWidth(dp(3));
        paint.setStyle(Paint.Style.STROKE);
        paint.setColor(palette.land());
        canvas.drawText(text, x, y, paint);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(palette.label());
        canvas.drawText(text, x, y, paint);
    }

    private float dp(float value) {
        return value * density;
    }
}
