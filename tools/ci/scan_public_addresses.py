#!/usr/bin/env python3
"""Fail a public check on IPv4 endpoint literals or private Tailscale DNS names.

This gate is secretless, so it also runs in fork pull requests. Its output
contains only redacted paths, line numbers, and finding categories.
"""
import argparse
import ipaddress
import json
import re
import subprocess
from pathlib import Path

TAILSCALE = re.compile(r"(?<![\w.-])(?:[a-z0-9][a-z0-9-]*\.)+ts\.net\b", re.IGNORECASE)
IPV4 = re.compile(r"(?<![\d.])(?:[0-9]{1,3}\.){3}[0-9]{1,3}(?!\d|\.[0-9])")
IP_DNS = re.compile(
    r"(?<![\d-])([0-9]{1,3}(?:[.-][0-9]{1,3}){3})\.(?:sslip\.io|nip\.io|xip\.io)\b", re.IGNORECASE
)
ADDRESS_WORD = re.compile(
    r"\b(?:ip|ip_addr|address|host|origin|server|endpoint|gateway|relay|allowed_ips)\b|(?:地址|入口|网关)",
    re.IGNORECASE,
)
ALLOW_FILE = "tools/ci/public_address_allowlist.json"


def load_allowlist(root):
    file = root / ALLOW_FILE
    if not file.is_file():
        return {}
    records = json.loads(file.read_text(encoding="utf-8"))
    if any(not record.get("reason") or not isinstance(record.get("ipv4"), list)
           or not all(public_ip(value) for value in record["ipv4"]) for record in records.values()):
        raise ValueError("Invalid IPv4 allowlist policy")
    return {name: set(record["ipv4"]) for name, record in records.items()}


def public_ip(value):
    try:
        ip = ipaddress.IPv4Address(value)
    except ValueError:
        return False
    return ip.is_global and not ip.is_multicast


def is_address(line, start, end):
    before, after = line[:start], line[end:]
    return (not before.endswith(("v", "V")) and (
        before.endswith(("//", "@"))
        or re.match(r"^:\d+(?:[^\d]|$)", after) is not None
        or bool(ADDRESS_WORD.search(line))
        or (before.endswith(('"', "'", chr(96))) and after.startswith(('"', "'", chr(96))))
        or line.strip() == line[start:end]
    ))


def findings(path, lines, allow=()):
    for number, line in enumerate(lines, 1):
        if TAILSCALE.search(line):
            yield number, "Tailscale hostname"
        if any(public_ip(m.group(1).replace("-", ".")) for m in IP_DNS.finditer(line)):
            yield number, "IP-derived DNS hostname"
        for match in IPV4.finditer(line):
            value = match.group()
            if public_ip(value) and value not in allow and is_address(line, *match.span()):
                yield number, "routable IPv4 literal"


def git_files(root):
    result = subprocess.run(
        ["git", "ls-files", "-z", "--cached", "--others", "--exclude-standard"],
        cwd=root, check=True, capture_output=True,
    )
    return sorted(set(result.stdout.decode("utf-8", "surrogateescape").split("\0")) - {""})


def redact_path(path):
    return IPV4.sub("<ip>", IP_DNS.sub("<ip-dns>", TAILSCALE.sub("<tailscale>", path)))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=Path(__file__).resolve().parents[2])
    args = parser.parse_args()
    allow = load_allowlist(args.root)
    count = 0
    for name in git_files(args.root):
        if name == ALLOW_FILE:
            continue
        path = args.root / name
        if path.is_symlink() or not path.is_file():
            continue
        data = path.read_bytes()
        if data.startswith((b"\xff\xfe", b"\xfe\xff")):
            content = data.decode("utf-16", "replace")
        elif b"\0" in data:
            continue
        else:
            content = data.decode("utf-8-sig", "replace")
        for number, kind in findings(name, content.splitlines(), allow.get(name, ())):
            print(f"{redact_path(name)}:{number}: {kind}")
            count += 1
    if count:
        print(f"FAIL: {count} sensitive address finding(s). Inject private values outside tracked source.")
        return 1
    print("PASS: no sensitive address findings in repository files.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
