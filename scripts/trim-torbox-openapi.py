#!/usr/bin/env python3
"""Keeps of TorBox's OpenAPI spec only what boat uses, for the contract test (boat.hoster.TorboxContractTest).

Refresh:
    curl -sS https://api.torbox.app/openapi.json -o /tmp/torbox-openapi.json
    python3 -I scripts/trim-torbox-openapi.py /tmp/torbox-openapi.json src/test/resources/torbox-openapi.json
"""
import json
import sys

# the endpoints boat.hoster.Torbox calls
USED = {
    "/v1/api/torrents/createtorrent": ["post"],
    "/v1/api/torrents/mylist": ["get"],
    "/v1/api/torrents/requestdl": ["get"],
    "/v1/api/torrents/controltorrent": ["post"],
    "/v1/api/torrents/checkcached": ["get"],
    "/v1/api/user/me": ["get"],
    "/v1/api/user/stats": ["get"],
}


def refs(node, found):
    if isinstance(node, dict):
        ref = node.get("$ref")
        if isinstance(ref, str) and ref.startswith("#/components/schemas/"):
            found.add(ref.rsplit("/", 1)[1])
        for value in node.values():
            refs(value, found)
    elif isinstance(node, list):
        for value in node:
            refs(value, found)


def main(source, target):
    with open(source, encoding="utf-8") as f:
        spec = json.load(f)
    paths = {path: {m: spec["paths"][path][m] for m in methods} for path, methods in USED.items()}
    schemas = spec.get("components", {}).get("schemas", {})
    needed, todo = set(), set()
    refs(paths, todo)
    while todo:
        name = todo.pop()
        if name in needed or name not in schemas:
            continue
        needed.add(name)
        refs(schemas[name], todo)
    trimmed = {
        "openapi": spec["openapi"],
        "info": {"title": spec["info"].get("title"), "version": spec["info"].get("version"),
                 "description": "Trimmed by scripts/trim-torbox-openapi.py to what boat uses."},
        "paths": paths,
        "components": {"schemas": {name: schemas[name] for name in sorted(needed)}},
    }
    with open(target, "w", encoding="utf-8") as f:
        json.dump(trimmed, f, indent=1, sort_keys=True, ensure_ascii=False)
        f.write("\n")


if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2])
