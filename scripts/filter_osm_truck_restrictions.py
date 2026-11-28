#!/usr/bin/env python3
"""Build the compact German truck restriction snapshot used by DriveGuard."""
import argparse
import json
import re
from pathlib import Path


HEIGHT_PRIORITY = {
    "maxheight:hgv": 0,
    "maxheight:hgv:signed": 1,
    "maxheight": 2,
    "maxheight:signed": 3,
    "maxheight:physical": 4,
}
WEIGHT_PRIORITY = {
    "maxweight:hgv": 0,
    "maxweightrating:hgv": 1,
    "maxweight": 2,
    "maxweightrating": 3,
    "maxweight:signed": 4,
    "maxweightrating:signed": 5,
}
FEET_INCHES = re.compile(r"^(\d+(?:\.\d+)?)\s*'\s*(\d+(?:\.\d+)?)?\s*(?:\"|in)?")
NUMBER = re.compile(r"[-+]?(?:\d+(?:\.\d*)?|\.\d+)")


def parse_value(raw: str, kind: str) -> float | None:
    value = raw.strip().lower().replace(",", ".")
    if not value or "conditional" in value or value in {"none", "unsigned", "default", "unknown", "no"}:
        return None
    if kind == "BRIDGE_HEIGHT":
        feet_inches = FEET_INCHES.match(value)
        if feet_inches:
            feet = float(feet_inches.group(1))
            inches = float(feet_inches.group(2) or 0)
            return feet * 0.3048 + inches * 0.0254
    match = NUMBER.search(value)
    if not match:
        return None
    number = float(match.group())
    if kind == "BRIDGE_HEIGHT":
        if "ft" in value or "feet" in value:
            number *= 0.3048
        elif "in" in value or "inch" in value or '"' in value:
            number *= 0.0254
    else:
        if "lbs" in value or "lb" in value:
            number *= 0.00045359237
        elif "st" in value:
            number *= 0.90718474
        elif "lt" in value:
            number *= 1.01604691
        elif "kg" in value:
            number /= 1000.0
    return number if number > 0 else None


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--input", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()

    source = json.loads(args.input.read_text(encoding="utf-8-sig"))
    best: dict[tuple[int, str], tuple[int, dict]] = {}
    values: dict[tuple[int, str], float] = {}
    for feature in source.get("features", []):
        props = feature.get("properties") or {}
        kind = props.get("restrictionType")
        key = props.get("tagKey")
        if kind == "BRIDGE_HEIGHT" and key in HEIGHT_PRIORITY:
            priority = HEIGHT_PRIORITY[key]
            parsed = parse_value(str(props.get("rawValue", "")), kind)
            if parsed is None or not 3.0 <= parsed <= 3.9:
                continue
        elif kind == "WEIGHT_LIMIT" and key in WEIGHT_PRIORITY:
            priority = WEIGHT_PRIORITY[key]
            parsed = parse_value(str(props.get("rawValue", "")), kind)
            if parsed is None or abs(parsed - 16.0) > 1e-6:
                continue
        else:
            continue

        way_id = int(props.get("osmWayId", 0))
        if way_id <= 0:
            continue
        identity = (way_id, kind)
        if identity not in best or priority < best[identity][0]:
            best[identity] = (priority, feature)
            values[identity] = parsed

    features = [best[key][1] for key in sorted(best)]
    output = dict(source)
    output["generator"] = "DriveGuard OSM restriction filter"
    output["restrictionCount"] = len(features)
    output["restrictionFilter"] = {
        "heightMetersInclusive": [3.0, 3.9],
        "weightTonnesExact": 16.0,
        "truckProfile": {"heightMeters": 4.0, "widthMeters": 2.55, "lengthMeters": 16.0, "grossWeightTonnes": 40.0},
        "deduplicatedBy": ["osmWayId", "restrictionType"],
        "conditionalAndDirectionalTags": "excluded",
    }
    output["features"] = features
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(output, ensure_ascii=False, separators=(",", ":")), encoding="utf-8")

    counts = {"BRIDGE_HEIGHT": 0, "WEIGHT_LIMIT": 0}
    for _, kind in best:
        counts[kind] += 1
    print(f"source_features={len(source.get('features', []))}")
    print(f"height_signs={counts['BRIDGE_HEIGHT']}")
    print(f"weight_signs_16t={counts['WEIGHT_LIMIT']}")
    print(f"total_unique_signs={len(features)}")
    print(f"output_bytes={args.output.stat().st_size}")
    print(f"osm_base={source.get('osmBase')}")


if __name__ == "__main__":
    main()
