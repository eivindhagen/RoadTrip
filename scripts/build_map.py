#!/usr/bin/env python3
"""Build a compact OSM overview with major roads and freeway ramps."""
from build_trip import ASSETS, CACHE, fetch, save
from urllib.parse import urlencode

ENDPOINT = "https://maps.mail.ru/osm/tools/overpass/api/interpreter"
HIGHWAYS = "motorway|motorway_link|trunk|trunk_link|primary|primary_link"
BOXES = [
    (45.58, -123.13, 46.14, -122.52),
    (46.14, -123.08, 46.75, -122.70),
    (46.75, -123.12, 47.18, -122.52),
    (47.18, -122.66, 47.79, -122.18),
    (47.79, -122.48, 48.39, -122.05),
    (48.39, -122.85, 49.01, -122.23),
    (49.01, -123.40, 49.37, -122.67),
    (49.37, -123.38, 50.18, -122.87),
]


def query_box(box, key, depth=0):
    bounds = ",".join(map(str, box))
    query = ('[out:json][timeout:60];(way[highway~"^(' + HIGHWAYS + ')$"](' + bounds +
             ');way[highway=rest_area](' + bounds + ');way[natural=coastline](' + bounds +
             '););out tags geom(' + bounds + ');')
    try:
        response = fetch(ENDPOINT + "?" + urlencode({"data": query}), CACHE / f"map-v2-{key}.json")
        if response.get("remark"):
            raise ValueError(response["remark"])
        return response["elements"]
    except (OSError, ValueError):
        if depth == 2:
            raise
        south, west, north, east = box
        middle = round((south + north) / 2, 4)
        return (query_box((south, west, middle, east), f"{key}a", depth + 1)
                + query_box((middle, west, north, east), f"{key}b", depth + 1))

def main():
    ways = {}
    for index, box in enumerate(BOXES):
        elements = query_box(box, str(index))
        print(index, len(elements), flush=True)
        for way in elements:
            tags = way.get("tags", {})
            kind = tags.get("highway", "coast")
            parts = []
            for p in way["geometry"]:
                if not p:
                    if parts and parts[-1]:
                        parts.append([])
                    continue
                if not parts:
                    parts.append([])
                parts[-1].append([round(p["lat"], 5), round(p["lon"], 5)])
            if kind == "rest_area":
                print("REST", tags.get("name"), parts[0][len(parts[0])//2], flush=True)
                continue
            for part in parts:
                if len(part) > 1:
                    name = tags.get("ref", tags.get("name", "")).replace("I 5", "I-5")
                    ways[(way["id"], tuple(part[0]))] = [kind, name, part]
    save(ASSETS / "roads.json", list(ways.values()))


if __name__ == "__main__":
    main()
