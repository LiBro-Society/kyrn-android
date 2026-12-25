#!/usr/bin/env python3
"""Generate a deterministic CycloneDX 1.5 JSON SBOM from Gradle lockfiles and Cargo.lock.

Inputs:
  - app/gradle.lockfile
  - gradle/verification-metadata.xml (for SHA-256 hashes of Maven artifacts)
  - tools/kyrn-arti/Cargo.lock (optional until native build is locked; included when present)

Zero external dependencies; output is byte-for-byte deterministic for a fixed
(source_commit, source_date_epoch, version, inputs) tuple.
"""
from __future__ import annotations

import argparse
import datetime
import json
import pathlib
import re
import sys
import xml.etree.ElementTree as ET
from typing import Any

MAX_FILE_BYTES = 16 * 1024 * 1024  # 16 MiB cap on any lock/metadata input
GRADLE_LOCK_LINE_RE = re.compile(
    r"^([A-Za-z0-9_.\-]+):([A-Za-z0-9_.\-]+):([A-Za-z0-9_.\-+]+)=([^\s]+)$"
)
CARGO_PKG_HEADER = "[[package]]"
CARGO_KV_RE = re.compile(r'^([a-zA-Z0-9_\-]+)\s*=\s*"([^"]*)"$')
SHA256_RE = re.compile(r"^[0-9a-f]{64}$")
COMMIT_RE = re.compile(r"^[0-9a-f]{40}([0-9a-f]{24})?$")


def _read_bounded_text(path: pathlib.Path) -> str:
    data = path.read_bytes()
    if len(data) > MAX_FILE_BYTES:
        raise ValueError(f"{path} exceeds {MAX_FILE_BYTES} bytes")
    return data.decode("utf-8")


def parse_gradle_lockfile(text: str) -> list[dict[str, str]]:
    """Parse app/gradle.lockfile into sorted unique (group, name, version) dicts."""
    seen: set[tuple[str, str, str]] = set()
    components: list[dict[str, str]] = []
    for raw_line in text.splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#") or line.startswith("empty="):
            continue
        match = GRADLE_LOCK_LINE_RE.match(line)
        if not match:
            raise ValueError(f"Malformed gradle.lockfile line: {line!r}")
        group, name, version, configs = match.groups()
        # Only include production runtime/compile classpaths in the release SBOM
        config_list = [c.strip() for c in configs.split(",") if c.strip()]
        if not any(
            "releaseRuntimeClasspath" in c
            or "releaseCompileClasspath" in c
            or c == "runtimeClasspath"
            for c in config_list
        ):
            continue
        key = (group, name, version)
        if key not in seen:
            seen.add(key)
            components.append({"group": group, "name": name, "version": version})
    components.sort(key=lambda c: (c["group"], c["name"], c["version"]))
    return components


def parse_verification_metadata(text: str) -> dict[tuple[str, str, str], str]:
    """Extract primary artifact SHA-256 hashes keyed by (group, name, version)."""
    root = ET.fromstring(text)
    hashes: dict[tuple[str, str, str], str] = {}
    for elem in root.iter():
        tag = elem.tag.rsplit("}", 1)[-1]
        if tag != "component":
            continue
        group = (elem.attrib.get("group") or "").strip()
        name = (elem.attrib.get("name") or "").strip()
        version = (elem.attrib.get("version") or "").strip()
        if not (group and name and version):
            continue
        chosen_sha: str | None = None
        fallback_sha: str | None = None
        for art in elem:
            if art.tag.rsplit("}", 1)[-1] != "artifact":
                continue
            art_name = art.attrib.get("name", "")
            sha_val: str | None = None
            for child in art:
                if child.tag.rsplit("}", 1)[-1] == "sha256":
                    val = (child.attrib.get("value") or "").strip().lower()
                    if SHA256_RE.match(val):
                        sha_val = val
                        break
            if not sha_val:
                continue
            if art_name.endswith((".aar", ".jar")):
                chosen_sha = sha_val
                break
            if fallback_sha is None:
                fallback_sha = sha_val
        final_sha = chosen_sha or fallback_sha
        if final_sha:
            hashes[(group, name, version)] = final_sha
    return hashes


def parse_cargo_lock(text: str) -> list[dict[str, str]]:
    """Parse Cargo.lock [[package]] blocks into sorted unique crate entries."""
    packages: list[dict[str, str]] = []
    current: dict[str, str] | None = None
    for raw_line in text.splitlines():
        line = raw_line.strip()
        if line == CARGO_PKG_HEADER:
            if current is not None:
                packages.append(current)
            current = {}
            continue
        if current is None or not line or line.startswith("#"):
            continue
        match = CARGO_KV_RE.match(line)
        if match:
            k, v = match.groups()
            if k in ("name", "version", "checksum"):
                current[k] = v
    if current is not None:
        packages.append(current)

    seen: set[tuple[str, str]] = set()
    result: list[dict[str, str]] = []
    for pkg in packages:
        name = pkg.get("name", "").strip()
        version = pkg.get("version", "").strip()
        checksum = pkg.get("checksum", "").strip().lower()
        if not name or not version:
            raise ValueError(f"Malformed Cargo.lock package entry: {pkg!r}")
        if checksum and not SHA256_RE.match(checksum):
            raise ValueError(f"Invalid Cargo.lock checksum for {name}@{version}: {checksum!r}")
        key = (name, version)
        if key not in seen:
            seen.add(key)
            entry = {"name": name, "version": version}
            if checksum:
                entry["sha256"] = checksum
            result.append(entry)
    result.sort(key=lambda c: (c["name"], c["version"]))
    return result


def build_sbom(
    *,
    app_version: str,
    source_commit: str,
    source_date_epoch: int,
    gradle_components: list[dict[str, str]],
    gradle_hashes: dict[tuple[str, str, str], str],
    cargo_components: list[dict[str, str]],
) -> dict[str, Any]:
    if not COMMIT_RE.match(source_commit):
        raise ValueError(f"Invalid source_commit: {source_commit!r}")
    if source_date_epoch < 0:
        raise ValueError(f"Invalid source_date_epoch: {source_date_epoch}")

    timestamp = datetime.datetime.fromtimestamp(
        source_date_epoch, tz=datetime.timezone.utc
    ).strftime("%Y-%m-%dT%H:%M:%SZ")

    cdx_components: list[dict[str, Any]] = []
    for comp in gradle_components:
        group = comp["group"]
        name = comp["name"]
        version = comp["version"]
        purl = f"pkg:maven/{group}/{name}@{version}"
        entry: dict[str, Any] = {
            "type": "library",
            "bom-ref": purl,
            "group": group,
            "name": name,
            "version": version,
            "purl": purl,
        }
        sha256 = gradle_hashes.get((group, name, version))
        if sha256:
            entry["hashes"] = [{"alg": "SHA-256", "content": sha256}]
        cdx_components.append(entry)

    for crate in cargo_components:
        name = crate["name"]
        version = crate["version"]
        purl = f"pkg:cargo/{name}@{version}"
        entry = {
            "type": "library",
            "bom-ref": purl,
            "name": name,
            "version": version,
            "purl": purl,
        }
        if "sha256" in crate:
            entry["hashes"] = [{"alg": "SHA-256", "content": crate["sha256"]}]
        cdx_components.append(entry)

    cdx_components.sort(key=lambda c: c["bom-ref"])

    return {
        "bomFormat": "CycloneDX",
        "specVersion": "1.5",
        "version": 1,
        "metadata": {
            "timestamp": timestamp,
            "component": {
                "type": "application",
                "name": "kyrn-android",
                "version": app_version,
                "licenses": [{"license": {"id": "MPL-2.0"}}],
                "properties": [
                    {"name": "kyrn:sourceCommit", "value": source_commit},
                    {"name": "kyrn:sourceDateEpoch", "value": str(source_date_epoch)},
                ],
            },
        },
        "components": cdx_components,
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Generate deterministic CycloneDX 1.5 SBOM.")
    parser.add_argument("--project-root", required=True, type=pathlib.Path)
    parser.add_argument("--output", required=True, type=pathlib.Path)
    parser.add_argument("--version", required=True, dest="app_version")
    parser.add_argument("--source-commit", required=True)
    parser.add_argument("--source-date-epoch", required=True, type=int)
    args = parser.parse_args(argv)

    root: pathlib.Path = args.project_root
    lockfile = root / "app" / "gradle.lockfile"
    verif = root / "gradle" / "verification-metadata.xml"
    cargo_lock = root / "tools" / "kyrn-arti" / "Cargo.lock"

    gradle_components = parse_gradle_lockfile(_read_bounded_text(lockfile))
    gradle_hashes = parse_verification_metadata(_read_bounded_text(verif))
    cargo_components = (
        parse_cargo_lock(_read_bounded_text(cargo_lock)) if cargo_lock.is_file() else []
    )

    sbom = build_sbom(
        app_version=args.app_version,
        source_commit=args.source_commit,
        source_date_epoch=args.source_date_epoch,
        gradle_components=gradle_components,
        gradle_hashes=gradle_hashes,
        cargo_components=cargo_components,
    )

    rendered = json.dumps(sbom, indent=2, sort_keys=False) + "\n"
    args.output.write_text(rendered, encoding="utf-8", newline="\n")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
