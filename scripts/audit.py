#!/usr/bin/env python3
"""Fail closed on unknown license metadata, OSV findings or an incomplete audit."""
import json
import os
import re
import sys
import urllib.request
import xml.etree.ElementTree as ET
from pathlib import Path

REPORTS = Path("app/build/reports/dependencies")
CACHE = Path(os.getenv("GRADLE_USER_HOME", Path.home() / ".gradle")) / "caches/modules-2/files-2.1"
ALLOW = {
    "theapachesoftwarelicenseversion20", "apachelicenseversion20", "theapachelicenseversion20", "apache20", "apachelicense20",
    "theapachelicense20", "apache2", "apacheversion20", "apachelicensev20",
    "mit", "mitlicense", "themitlicense", "bsd2clause", "bsd3clause", "isc",
}


def pom_licenses(component, depth=0):
    if depth > 5 or not re.fullmatch(r"[\w-]+(?:\.[\w-]+)*:[\w-][\w.-]*:[\w-][\w.+-]*", component):
        raise ValueError("Invalid parent POM reference")
    group, module, version = component.split(":")
    path = CACHE / group / module / version
    filename = f"{module}-{version}.pom"
    files = list(path.glob("*/" + filename))
    if len(files) == 1:
        xml = files[0].read_bytes()
    elif not files:
        # A Gradle .module file can be selected without caching the associated POM.
        google = group.startswith(("androidx.", "com.android.", "com.google.android."))
        base = "https://dl.google.com/dl/android/maven2" if google else "https://repo.maven.apache.org/maven2"
        url = f"{base}/{group.replace('.', '/')}/{module}/{version}/{filename}"
        with urllib.request.urlopen(url, timeout=30) as response:
            xml = response.read(1_000_000)
    else:
        raise ValueError("Ambiguous local POM")
    project = ET.fromstring(xml)
    parent = project.find("{*}parent")
    if project.find("{*}licenses") is None and parent is not None:
        ref = ":".join(parent.findtext("{*}" + key, "") for key in ("groupId", "artifactId", "version"))
        return pom_licenses(ref, depth + 1)
    return [
        {"name": license.findtext("{*}name", "").strip(), "url": license.findtext("{*}url", "").strip()}
        for license in project.findall("{*}licenses/{*}license")
    ]


def query_osv(items):
    queries = []
    for item in items:
        package, version = item.rsplit(":", 1)
        queries.append({"package": {"ecosystem": "Maven", "name": package}, "version": version})
    request = urllib.request.Request(
        "https://api.osv.dev/v1/querybatch", data=json.dumps({"queries": queries}).encode(),
        headers={"Content-Type": "application/json"},
    )
    with urllib.request.urlopen(request, timeout=60) as response:
        results = json.load(response)["results"]
    if len(results) != len(items):
        raise ValueError("Incomplete response from OSV")
    return results


def main():
    items = (REPORTS / "runtime.txt").read_text().splitlines()
    if not items or any(not re.fullmatch(r"[\w.-]+:[\w.-]+:[\w.+-]+", item) for item in items):
        sys.exit("Invalid dependency inventory")
    failures = []
    records = {}
    for item in items:
        records[item] = {}
        try:
            licenses = pom_licenses(item)
            records[item]["licenses"] = licenses
            if not licenses or not all(re.sub("[^a-z0-9]", "", lic["name"].lower()) in ALLOW for lic in licenses):
                failures.append(f"{item} needs legal review: {licenses}")
        except Exception as error:
            failures.append(f"{item} license lookup failed: {error}")
    for offset in range(0, len(items), 100):
        batch = items[offset:offset + 100]
        try:
            for item, result in zip(batch, query_osv(batch)):
                if not isinstance(result, dict) or set(result) - {"vulns"}:
                    raise ValueError("Unexpected or paginated result")
                ids = [v["id"] for v in result.get("vulns", [])]
                records[item]["osv"] = ids
                if ids:
                    failures.append(f"{item}: {ids}")
        except Exception as error:
            failures.append(f"OSV audit unavailable: {error}")
    (REPORTS / "audit.json").write_text(json.dumps(records, indent=2) + "\n")
    print(f"Release runtime dependencies: {len(items)}")
    if failures:
        sys.exit("\n".join(failures))
    print("All declared licenses on allowlist. No OSV matches returned.")


if __name__ == "__main__":
    main()
