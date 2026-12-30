#!/usr/bin/env python3
"""Unit and fixed-seed malformed-input tests for generate-sbom.py."""
from __future__ import annotations

import importlib.util
import json
import pathlib
import random
import tempfile
import unittest
import xml.etree.ElementTree as ET

SCRIPT_PATH = pathlib.Path(__file__).with_name("generate-sbom.py")
SPEC = importlib.util.spec_from_file_location("generate_sbom", SCRIPT_PATH)
assert SPEC and SPEC.loader
MOD = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(MOD)


class GenerateSbomTest(unittest.TestCase):
    def test_deterministic_output_and_filtering(self) -> None:
        lock = "\n".join(
            [
                "# Gradle lockfile",
                "org.bouncycastle:bcprov-jdk18on:1.87=debugRuntimeClasspath,releaseRuntimeClasspath",
                "junit:junit:4.13.2=debugUnitTestRuntimeClasspath",
                "com.squareup.okhttp3:okhttp:5.4.0=releaseCompileClasspath,releaseRuntimeClasspath",
                "empty=androidApis",
            ]
        )
        verif = """<?xml version="1.0" encoding="UTF-8"?>
        <verification-metadata xmlns="https://schema.gradle.org/dependency-verification">
          <components>
            <component group="org.bouncycastle" name="bcprov-jdk18on" version="1.87">
              <artifact name="bcprov-jdk18on-1.87.jar">
                <sha256 value="aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"/>
              </artifact>
            </component>
          </components>
        </verification-metadata>
        """
        cargo = """
        [[package]]
        name = "arti-client"
        version = "0.49.0"
        checksum = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        """
        g_comps = MOD.parse_gradle_lockfile(lock)
        g_hashes = MOD.parse_verification_metadata(verif)
        c_comps = MOD.parse_cargo_lock(cargo)

        sbom1 = MOD.build_sbom(
            app_version="1.2.0",
            source_commit="a" * 40,
            source_date_epoch=1785193050,
            gradle_components=g_comps,
            gradle_hashes=g_hashes,
            cargo_components=c_comps,
        )
        sbom2 = MOD.build_sbom(
            app_version="1.2.0",
            source_commit="a" * 40,
            source_date_epoch=1785193050,
            gradle_components=g_comps,
            gradle_hashes=g_hashes,
            cargo_components=c_comps,
        )
        self.assertEqual(json.dumps(sbom1), json.dumps(sbom2))
        purls = [c["purl"] for c in sbom1["components"]]
        self.assertEqual(
            purls,
            [
                "pkg:cargo/arti-client@0.49.0",
                "pkg:maven/com.squareup.okhttp3/okhttp@5.4.0",
                "pkg:maven/org.bouncycastle/bcprov-jdk18on@1.87",
            ],
        )
        bc = [c for c in sbom1["components"] if c["name"] == "bcprov-jdk18on"][0]
        self.assertEqual(bc["hashes"][0]["content"], "a" * 64)

    def test_malformed_inputs_rejected_cleanly_fixed_seed(self) -> None:
        rng = random.Random(20261222)
        for _ in range(50):
            garbage = "".join(
                rng.choice("abc:=-/[]\"'\n\t!@#$%^&*()") for _ in range(rng.randint(1, 80))
            )
            try:
                MOD.parse_gradle_lockfile(garbage)
            except ValueError:
                pass
            try:
                MOD.parse_verification_metadata(garbage)
            except ET.ParseError:
                pass
            try:
                MOD.parse_cargo_lock(garbage)
            except ValueError:
                pass

        with self.assertRaises(ValueError):
            MOD.parse_gradle_lockfile("not-a-valid-lock-line")
        with self.assertRaises(ValueError):
            MOD.parse_cargo_lock('[[package]]\nname = "foo"\nversion = "1.0"\nchecksum = "bad"')
        with self.assertRaises(ValueError):
            MOD.build_sbom(
                app_version="1.2.0",
                source_commit="not-a-sha",
                source_date_epoch=1,
                gradle_components=[],
                gradle_hashes={},
                cargo_components=[],
            )

    def test_end_to_end_on_live_repo(self) -> None:
        repo_root = SCRIPT_PATH.parents[2]
        with tempfile.TemporaryDirectory() as tmp:
            out = pathlib.Path(tmp) / "SBOM.cdx.json"
            rc = MOD.main(
                [
                    "--project-root",
                    str(repo_root),
                    "--output",
                    str(out),
                    "--version",
                    "1.2.0",
                    "--source-commit",
                    "0" * 40,
                    "--source-date-epoch",
                    "1785193050",
                ]
            )
            self.assertEqual(rc, 0)
            parsed = json.loads(out.read_text(encoding="utf-8"))
            self.assertEqual(parsed["bomFormat"], "CycloneDX")
            self.assertGreater(len(parsed["components"]), 20)


if __name__ == "__main__":
    unittest.main()
