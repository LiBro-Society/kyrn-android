#!/usr/bin/env python3
"""Verify zero GPL/LGPL/AGPL transitive crates in tools/kyrn-arti Cargo metadata."""
from __future__ import annotations

import json
import re
import subprocess
import sys

FORBIDDEN_TOKENS = ("GPL", "LGPL", "AGPL")
_TOKEN_RE = re.compile(r"\s*(\(|\)|/|[^\s()/]+)")


class SpdxParseError(ValueError):
    """Raised when an SPDX license expression is empty or syntactically malformed."""


def _is_license_id_allowed(token: str) -> bool:
    upper = token.upper()
    return not any(forbidden in upper for forbidden in FORBIDDEN_TOKENS)


def _tokenize(expr: str) -> list[str]:
    tokens: list[str] = []
    pos = 0
    while pos < len(expr):
        m = _TOKEN_RE.match(expr, pos)
        if not m:
            raise SpdxParseError(f"Unexpected character at offset {pos} in {expr!r}")
        tokens.append(m.group(1))
        pos = m.end()
        while pos < len(expr) and expr[pos].isspace():
            pos += 1
    return tokens


class _SpdxEvaluator:
    """Recursive-descent SPDX boolean evaluator (precedence: WITH > AND > OR)."""

    def __init__(self, tokens: list[str]) -> None:
        self._tokens = tokens
        self._pos = 0

    def _peek(self) -> str | None:
        return self._tokens[self._pos] if self._pos < len(self._tokens) else None

    def _consume(self) -> str:
        tok = self._tokens[self._pos]
        self._pos += 1
        return tok

    def evaluate(self) -> bool:
        if not self._tokens:
            raise SpdxParseError("Empty SPDX expression")
        result = self._parse_or()
        if self._pos != len(self._tokens):
            raise SpdxParseError(f"Unexpected trailing token {self._peek()!r}")
        return result

    def _parse_or(self) -> bool:
        left = self._parse_and()
        while self._peek() in ("OR", "/"):
            self._consume()
            right = self._parse_and()
            left = left or right
        return left

    def _parse_and(self) -> bool:
        left = self._parse_primary()
        while self._peek() == "AND":
            self._consume()
            right = self._parse_primary()
            left = left and right
        return left

    def _parse_primary(self) -> bool:
        tok = self._peek()
        if tok is None:
            raise SpdxParseError("Unexpected end of SPDX expression")
        if tok == "(":
            self._consume()
            val = self._parse_or()
            if self._peek() != ")":
                raise SpdxParseError("Missing closing parenthesis in SPDX expression")
            self._consume()
            return val
        if tok in (")", "AND", "OR", "WITH", "/"):
            raise SpdxParseError(f"Unexpected operator token {tok!r}")
        license_id = self._consume()
        allowed = _is_license_id_allowed(license_id)
        if self._peek() == "WITH":
            self._consume()
            exc = self._peek()
            if exc is None or exc in ("(", ")", "AND", "OR", "WITH", "/"):
                raise SpdxParseError("Expected exception identifier after WITH")
            exception_id = self._consume()
            allowed = allowed and _is_license_id_allowed(exception_id)
        return allowed


def is_spdx_expression_allowed(expr: str) -> bool:
    """Return True iff expr is valid SPDX and has at least one branch free of GPL/LGPL/AGPL."""
    stripped = (expr or "").strip()
    if not stripped:
        return False
    tokens = _tokenize(stripped)
    return _SpdxEvaluator(tokens).evaluate()


def audit_packages(packages: list[dict]) -> list[str]:
    """Audit Cargo metadata package dicts, failing closed on missing or copyleft licenses."""
    violations: list[str] = []
    for pkg in packages:
        name = pkg.get("name", "<unknown>")
        version = pkg.get("version", "")
        raw_license = (pkg.get("license") or "").strip()
        if not raw_license:
            violations.append(
                f"{name} {version}: missing SPDX license expression (license_file alone is not accepted)"
            )
            continue
        try:
            allowed = is_spdx_expression_allowed(raw_license)
        except SpdxParseError as exc:
            violations.append(f"{name} {version}: malformed SPDX license '{raw_license}' ({exc})")
            continue
        if not allowed:
            violations.append(f"{name} {version}: forbidden license '{raw_license}'")
    return violations


def main() -> int:
    proc = subprocess.run(
        ["cargo", "metadata", "--format-version", "1", "--locked"],
        capture_output=True,
        text=True,
        check=True,
    )
    meta = json.loads(proc.stdout)
    packages = meta.get("packages", [])
    violations = audit_packages(packages)
    if violations:
        print("License audit FAILED:", file=sys.stderr)
        for v in violations:
            print(f"  - {v}", file=sys.stderr)
        return 1
    print(f"License audit PASSED ({len(packages)} crates checked, zero GPL/LGPL/AGPL).")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
