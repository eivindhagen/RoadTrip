#!/usr/bin/env python3
"""Build the bundled northbound and southbound corridors from OSM routing and AFDC snapshots."""
import bisect
import hashlib
import json
import math
import re
import sys
import tempfile
import time
import urllib.parse
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
CACHE = Path(tempfile.gettempdir()) / "roadtrip-build"
CACHE.mkdir(exist_ok=True)
ASSETS = ROOT / "app/src/main/assets"
OSRM = "https://routing.openstreetmap.de/routed-car/route/v1/driving/"
AFDC = "https://developer.nlr.gov/api/alt-fuel-stations/v1.json"
NAMES = {"eVgo Network": "EVgo", "BCHYDRO": "BC Hydro", "ChargePoint Network": "ChargePoint",
         "Tesla": "Tesla Supercharger", "7CHARGE": "7Charge", "EVCS": "EVCS"}
PLUGS = {"J1772COMBO": "CCS", "CHADEMO": "CHAdeMO", "TESLA": "NACS"}
ORIGIN = [-122.6768, 45.632]
DESTINATION = [-122.94555, 50.11428]  # Blackcomb Gondola base access
BORDER = [-122.756035, 49.002086]


def save(path, data):
    path.write_text(json.dumps(data, separators=(",", ":"), ensure_ascii=False) + "\n")


def fetch(url, cache_path):
    if cache_path.exists():
        return json.loads(cache_path.read_text())
    for attempt in range(3):
        try:
            request = urllib.request.Request(url, headers={"User-Agent": "RoadTripCorridor/1.0 (offline route pack)"})
            with urllib.request.urlopen(request, timeout=60) as response:
                data = json.load(response)
            save(cache_path, data)
            return data
        except (OSError, ValueError):
            if attempt == 2:
                raise
            time.sleep(2 ** (attempt + 1))


def route(points, bearings=None, straight=False):
    pairs = ";".join(",".join(f"{value:.6f}" for value in point) for point in points)
    params = {"overview": "full", "geometries": "geojson", "steps": "true", "continue_straight": str(straight).lower()}
    if bearings:
        params["bearings"] = ";".join("" if value is None else f"{value},30" for value in bearings)
    url = OSRM + pairs + "?" + urllib.parse.urlencode(params)
    path = CACHE / (hashlib.sha256(url.encode()).hexdigest() + ".json")
    if not path.exists():
        time.sleep(1.05)
    return fetch(url, path)["routes"][0]


def hypot(a, b):
    scale = 111_195 * math.cos(math.radians((a[1] + b[1]) / 2))
    return math.hypot((b[0] - a[0]) * scale, (b[1] - a[1]) * 111_195)


def bearing(a, b):
    return round(math.degrees(math.atan2((b[0] - a[0]) * math.cos(math.radians(a[1])), b[1] - a[1]))) % 360


def describe(step):
    action = step["maneuver"]["type"]
    direction = step["maneuver"].get("modifier", "straight")
    name = step.get("name", "")
    ref = step.get("ref", "")
    road = " / ".join(dict.fromkeys(x for x in (ref, name) if x)).replace("I 5", "I-5")
    onto = f" onto {road}" if road else ""
    exits = step.get("exits", "").split(";")[0]
    signs = step.get("destinations", "").split(";")[0]
    if action == "arrive":
        return "Arrive at your destination"
    if action == "depart":
        return f"Head along {road}" if road else "Follow the highlighted road"
    if action == "off ramp":
        return (f"Take exit {exits}" if exits else "Take the exit") + (f" toward {signs}" if signs else onto)
    if action in ("roundabout", "rotary"):
        number = step["maneuver"].get("exit")
        return (f"At the roundabout, take exit {number}" if number else "Enter the roundabout") + onto
    if action in ("exit roundabout", "exit rotary"):
        return "Exit the roundabout" + onto
    if action == "merge":
        return "Merge" + onto
    if action == "on ramp":
        return "Take the entrance ramp" + onto
    if direction == "uturn":
        return "Make a U-turn" + onto
    side = "left" if "left" in direction else "right"
    if action in ("fork", "end of road", "turn") and direction != "straight":
        return (f"Keep {side}" if action == "fork" else f"Turn {side}") + onto
    if direction == "straight" and action not in ("new name", "notification"):
        return "Continue straight" + onto
    return f"Continue on {road}" if road else "Follow the highlighted road"


def pack(legs):
    points, steps = [], []
    meters = seconds = 0
    for leg in legs:
        for step in leg["steps"]:
            geometry = step["geometry"]["coordinates"]
            lengths = [0.0]
            for a, b in zip(geometry, geometry[1:]):
                lengths.append(lengths[-1] + hypot(a, b))
            if step["maneuver"]["type"] != "notification":
                steps.append([round(meters), describe(step), step["maneuver"].get("modifier", "straight"),
                              step["maneuver"]["type"]])
            for i, ((lon, lat), length) in enumerate(zip(geometry, lengths)):
                if points and i == 0:
                    continue
                fraction = length / lengths[-1] if lengths[-1] else 0
                points.append([lat, lon, round(meters + step["distance"] * fraction, 1),
                               round(seconds + step["duration"] * fraction, 1)])
            meters += step["distance"]
            seconds += step["duration"]
    return {"p": points, "steps": steps}


def nearest(points, coord):
    return min(range(len(points)), key=lambda i: hypot(points[i][1::-1], coord))


def stop_station(s):
    plugs = {}
    for unit in s.get("ev_charging_units") or []:
        if unit["charging_level"] != "dc_fast":
            continue
        for plug, stats in unit["connectors"].items():
            if plug in PLUGS and stats.get("port_count"):
                label = PLUGS[plug]
                plugs[label] = max(plugs.get(label, 0), stats.get("power_kw") or 0)
    if not plugs:
        plugs = {PLUGS[plug]: 0 for plug in s["ev_connector_types"] or [] if plug in PLUGS}
    hours = s["access_days_time"] or ""
    access = "public"
    if s["ev_network"] == "Tesla":
        access = "partner" if "partner enabled" in hours.lower() else "tesla"
        if "CCS" in plugs:
            access = "magic"
    return {"id": str(s["id"]), "name": re.sub(r"\s*-\s*Tesla Supercharger$", "", s["station_name"]),
            "town": s["city"] + ", " + s["state"], "address": s["street_address"],
            "coord": [s["longitude"], s["latitude"]], "bc": s["country"] == "CA",
            "network": NAMES.get(s["ev_network"], s["ev_network"]), "plugs": plugs,
            "confirmed": s["date_last_confirmed"], "access": access, "chargerText": hours,
            "charger": "24h" if re.match(r"^24 hours daily\b", hours, re.I) else "",
            "chargerUrl": s["ev_network_web"] or "https://afdc.energy.gov/stations/#/station/" + str(s["id"]),
            "phone": s["station_phone"] or "", "ports": s["ev_dc_fast_num"]}


def stations():
    for province, country in (("WA", "US"), ("BC", "CA")):
        path = CACHE / (province + ".json")
        if path.exists():
            records = json.loads(path.read_text())
        else:
            query = urllib.parse.urlencode(dict(api_key="DEMO_KEY", fuel_type="ELEC", state=province, country=country,
                                               status="E", access="public", ev_charging_level="dc_fast"))
            records = fetch(AFDC + "?" + query, path)["fuel_stations"]
        if isinstance(records, dict):
            records = records["fuel_stations"]
        for s in records:
            if s["restricted_access"] or s["unverified"] or not s["ev_dc_fast_num"] or s["access_detail_code"] == "CALL":
                continue
            item = stop_station(s)
            if item["plugs"]:
                yield item


def branch_for(stop, main):
    points = main["p"]
    index = nearest(points, stop["coord"])
    near = points[index][2]
    before = max((i for i in range(index) if points[i][2] <= near - 8500), default=0)
    after = next((i for i in range(index + 1, len(points)) if points[i][2] >= near + 8500), len(points) - 1)
    if points[before][2] < main["border"] < points[after][2]:
        distances = [point[2] for point in points]
        if stop.get("bc", False) == main["southbound"]:
            after = bisect.bisect_left(distances, main["border"] - 80)
        else:
            before = bisect.bisect_right(distances, main["border"] + 80)
    coords = [points[before][1::-1], stop["coord"], points[after][1::-1]]
    bearings = [bearing(coords[0], points[before + 1][1::-1]), None,
                bearing(points[after - 1][1::-1], coords[-1])]
    result = route(coords, bearings)
    first, second = (pack([leg]) for leg in result["legs"])
    snap = hypot(first["p"][-1][1::-1], stop["coord"])
    extra = first["p"][-1][2] + second["p"][-1][2] - (points[after][2] - points[before][2])
    if snap > 150 or extra > 8500:
        raise ValueError(f"Access too far from corridor ({snap:.0f} m snap, {extra:.0f} m extra)")
    indices = {tuple(p[:2]): i for i, p in enumerate(points[before:after + 1], before)}
    fork, split = before, 0
    for i, p in enumerate(first["p"]):
        match = indices.get(tuple(p[:2]))
        if match is not None and match >= fork:
            fork, split = match, i
        elif i > 0:
            break
    rejoin, join = after, len(second["p"]) - 1
    for i in range(join, -1, -1):
        match = indices.get(tuple(second["p"][i][:2]))
        if match is not None and match <= rejoin:
            rejoin, join = match, i
        elif i < len(second["p"]) - 1:
            break
    if fork > rejoin:
        rejoin, join = after, len(second["p"]) - 1
    stop.update(fork=points[fork][2], rejoin=points[rejoin][2], inbound=trim(first, split, len(first["p"])-1),
                outbound=trim(second, 0, join))


def trim(path, start, end):
    points = path["p"][start:end + 1]
    meters, seconds = points[0][2:]
    upper = points[-1][2]
    steps = [[max(0, round(at - meters)), text, side, kind]
             for at, text, side, kind in path["steps"]
             if meters - 0.55 <= at <= upper + 0.55 and kind not in ("depart", "arrive")]
    return {"p": [[lat, lon, round(d - meters, 1), round(t - seconds, 1)] for lat, lon, d, t in points], "steps": steps}


def corridor(points, border, *, bearings=None, southbound=False, general_passenger=False):
    result = route(points, bearings=bearings, straight=len(points) > 2)
    if general_passenger:
        for leg in result["legs"]:
            for step in leg["steps"]:
                lane_name = step["name"].casefold()
                if any(word in lane_name for word in ("nexus", "customs bus", "truck lane")):
                    raise ValueError(f"Route uses a restricted border lane: {step['name']}")
    main = pack(result["legs"])
    main["steps"] = [step for step in main["steps"] if step[3] not in ("arrive", "depart")
                     or step[0] in (0, round(main["p"][-1][2]))]
    main["border"] = main["p"][nearest(main["p"], border)][2]
    main["southbound"] = southbound
    return main


def stops_on(main, candidates, base=None):
    stops = []
    base_main = base or main
    main_locations = {p[2]: tuple(p[:2]) for p in base_main["p"]}
    positions = {tuple(p[:2]): p[2] for p in main["p"]}
    for candidate in candidates:
        stop = dict(candidate)
        if base is not None:
            fork = positions.get(main_locations[stop["fork"]])
            rejoin = positions.get(main_locations[stop["rejoin"]])
            near_border = abs(stop["fork"] - base_main["border"]) < 18000
        if base is not None and not near_border and fork is not None and rejoin is not None:
            stop.update(fork=fork, rejoin=rejoin)
        else:
            try:
                branch_for(stop, main)
            except ValueError as error:
                print("SKIPPED", stop["id"], stop["name"], error, flush=True)
                continue
        stops.append(stop)
        print(stop["id"], stop["name"], round(stop["fork"]/1000, 1), flush=True)
    stops.sort(key=lambda s: s["fork"])
    return stops


def save_pack(filename, main, stops):
    ASSETS.mkdir(parents=True, exist_ok=True)
    save(ASSETS / filename, {"date": "2026-12-10", "route": main, "stops": stops})


def build_south(candidates):
    candidates = [s for s in candidates if s.get("direction") != "north"]
    # Pin the route to public passenger lanes so OSRM cannot choose the adjacent NEXUS lanes.
    peace = corridor([DESTINATION, [-122.75678, 49.001806], ORIGIN], [-122.757036, 49.002086],
                     bearings=[None, 148, None], southbound=True, general_passenger=True)
    stops = stops_on(peace, candidates)
    save_pack("trip_south.json", peace, stops)
    pacific = corridor([DESTINATION, [-122.735284, 49.002994], ORIGIN], [-122.73565, 49.0021],
                       bearings=[None, 210, None], southbound=True, general_passenger=True)
    save_pack("trip_south_pacific.json", pacific, stops_on(pacific, stops, peace))


def main():
    curated = json.loads((ROOT / "scripts/stop_services.json").read_text())
    chargers = {s["id"]: s for s in stations()}
    candidates = []
    for item in curated:
        if item["id"] in chargers:
            candidates.append(chargers[item["id"]] | item)
        elif "coord" in item:
            candidates.append(item)
        else:
            raise ValueError("AFDC station missing " + item["id"])

    if "--south" not in sys.argv:
        north = corridor([ORIGIN, DESTINATION], BORDER)
        if "--list" in sys.argv:
            for stop in sorted(chargers.values(), key=lambda s: s["coord"][1]):
                p = north["p"][nearest(north["p"], stop["coord"])]
                if hypot(stop["coord"], p[1::-1]) < 2300:
                    print(stop["id"], round(p[2] / 1000), stop["town"], stop["name"], stop["address"],
                          stop["plugs"], stop["chargerText"])
            return
        stops = stops_on(north, [s for s in candidates if s.get("direction") != "south"])
        save_pack("trip.json", north, stops)
        pacific = corridor([ORIGIN, [-122.73475, 48.9957], DESTINATION], [-122.73477, 49.002],
                           general_passenger=True)
        save_pack("trip_pacific.json", pacific, stops_on(pacific, stops, north))

    if "--north" not in sys.argv:
        build_south(candidates)


if __name__ == "__main__":
    main()
