#!/usr/bin/env python3
"""Compares the URLs of the search engines with the indexer definitions of Prowlarr.

Run it from anywhere, it needs the internet. It exits with 1 if an engine uses an address Prowlarr doesn't list as
current. Only github.com is asked, the search sites are not contacted.
"""
import io
import re
import sys
import tarfile
import urllib.request
from pathlib import Path
from urllib.parse import urlparse

DEFINITIONS = "https://codeload.github.com/Prowlarr/Indexers/tar.gz/refs/heads/master"
ENGINES = Path(__file__).resolve().parent.parent / "src/main/java/boat/torrent/searchEngines"

# engine class -> id of the Prowlarr definition
IDS = {
    "EZTV": "eztv",
    "ExtraTorrent": "extratorrent-st",
    "Kat": "kickasstorrents-to",
    "Knaben": "knaben",
    "LimeTorrents": "limetorrents",
    "NyaaSi": "nyaasi",
    "PirateBay": "thepiratebay",
    "TorrentDownload": "torrentdownload",
    "TorrentDownloads": "torrentdownloads",
    "TorrentProject": "torrentproject2",
    "TorrentsCSV": "torrentscsv",
    "Uindex": "uindex",
    "YTS": "yts",
}


def host(url):
    name = urlparse(url if "//" in url else "//" + url).hostname or ""
    return name.removeprefix("www.")


def load_definitions():
    """The newest version of every definition, by id."""
    with urllib.request.urlopen(DEFINITIONS, timeout=60) as response:
        archive = io.BytesIO(response.read())
    newest = {}
    with tarfile.open(fileobj=archive, mode="r:gz") as tar:
        for member in tar:
            match = re.search(r"/definitions/v(\d+)/([^/]+)\.yml$", member.name)
            if not match or not member.isfile():
                continue
            version, name = int(match.group(1)), match.group(2)
            if name not in newest or version > newest[name][0]:
                newest[name] = (version, tar.extractfile(member).read().decode("utf-8"))
    return {name: text for name, (_, text) in newest.items()}


def links(definition, key):
    block = re.search(rf"^{key}:\n((?:[ \t]+.*\n)+)", definition, re.M)
    return re.findall(r"^[ \t]+- ([^\s#]+)", block.group(1), re.M) if block else []


def api_host(definition):
    """Some sites serve their API on another host, a setting of the definition."""
    match = re.search(r"- name: apiurl\n(?:[ \t]+(?!- ).*\n)*?[ \t]+default: ([^\s#]+)", definition)
    return host(match.group(1)) if match else None


def check(url, definition):
    current = [host(link) for link in links(definition, "links")]
    api = api_host(definition)
    if host(url) == api or (api is None and host(url) in current):
        return "ok", ""
    suggestion = api or (links(definition, "links") or ["?"])[0]
    legacy = [host(link) for link in links(definition, "legacylinks")]
    status = "LEGACY" if host(url) in legacy else "UNLISTED"
    return status, f"Prowlarr uses {suggestion}"


def main():
    definitions = load_definitions()
    outdated = False
    for source in sorted(ENGINES.glob("*.kt")):
        match = re.search(r'fun getBaseUrl\(\)[^{]*\{\s*return "([^"]+)"', source.read_text(encoding="utf-8"))
        if not match:
            continue
        engine, url = source.stem, match.group(1)
        definition = definitions.get(IDS.get(engine, ""))
        if definition is None:
            status, hint = "unchecked", "no Prowlarr definition"
        else:
            status, hint = check(url, definition)
        outdated = outdated or status in ("LEGACY", "UNLISTED")
        print(f"{status:9} {engine:17} {url} {hint}".rstrip())
    return 1 if outdated else 0


if __name__ == "__main__":
    sys.exit(main())
