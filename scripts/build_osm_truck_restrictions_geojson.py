#!/usr/bin/env python3
"""Merge Overpass JSON chunks into a compact DriveGuard restriction GeoJSON."""
import argparse
import json
import re
from pathlib import Path


HEIGHT = re.compile(r"^maxheight(?::.*)?$")
WEIGHT = re.compile(r"^max(?:weight|weightrating)(?::.*)?$")


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--region", required=True)
    parser.add_argument("--input", action="append", required=True, type=Path)
    args = parser.parse_args()

    records: dict[tuple[int, str], dict] = {}
    timestamps: list[str] = []
    total_ways = 0
    for source in args.input:
        data = json.loads(source.read_text(encoding="utf-8-sig"))
        if data.get("remark"):
            raise SystemExit(f"Refusing incomplete Overpass response ({source}): {data['remark']}")
        stamp = data.get("osm3s", {}).get("timestamp_osm_base")
        if stamp:
            timestamps.append(stamp)
        for way in data.get("elements", []):
            if way.get("type") != "way":
                continue
            tags = way.get("tags") or {}
            center = way.get("center") or way.get("bounds", {})
            if "lat" not in center or "lon" not in center:
                continue
            way_id = int(way["id"])
            total_ways += 1
            for key, raw in tags.items():
                if not (HEIGHT.fullmatch(key) or WEIGHT.fullmatch(key)):
                    continue
                if raw is None or str(raw).strip() == "":
                    continue
                records[(way_id, key)] = {
                    "restrictionType": "BRIDGE_HEIGHT" if HEIGHT.fullmatch(key) else "WEIGHT_LIMIT",
                    "osmWayId": way_id,
                    "tagKey": key,
                    "rawValue": str(raw),
                    "roadName": tags.get("name"),
                    "_coordinates": [float(center["lon"]), float(center["lat"])],
                }

    features = []
    for (way_id, key), props in sorted(records.items()):
        point = props.pop("_coordinates")
        features.append({
            "type": "Feature",
            "geometry": {"type": "Point", "coordinates": point},
            "properties": props,
        })

    output = {
        "type": "FeatureCollection",
        "generator": "DriveGuard OSM restriction importer",
        "source": "OpenStreetMap contributors",
        "license": "ODbL-1.0",
        "region": args.region,
        "osmBase": sorted(set(timestamps)),
        "sourceWayCount": total_ways,
        "restrictionCount": len(features),
        "features": features,
    }
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(output, ensure_ascii=False, separators=(",", ":")), encoding="utf-8")
    print(f"region={args.region} source_ways={total_ways} restrictions={len(features)} bytes={args.output.stat().st_size}")


if __name__ == "__main__":
    main()
