#!/usr/bin/env python3
"""Summarize Gradle XML results, including disabled Live tests."""
from pathlib import Path
import xml.etree.ElementTree as ET

counts = {}
for path in Path(".").glob("**/build/test-results/*/TEST-*.xml"):
    suite = ET.parse(path).getroot()
    module = str(path).split("/build/")[0]
    total = counts.setdefault(module, [0, 0, 0])
    for index, key in enumerate(("tests", "skipped", "failures")):
        total[index] += int(suite.get(key, "0"))
for module, (tests, skipped, failures) in sorted(counts.items()):
    print(f"{module}: {tests} tests, {skipped} skipped, {failures} failed")
print("total:", sum(row[0] for row in counts.values()))
