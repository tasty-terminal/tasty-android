#!/usr/bin/env python3
"""Checks that every app language folder exists and holds exactly the translatable strings.

    scripts/check-translations.py

Android Lint already fails on a key missing from a language folder, on a key only a language
folder has, and on placeholders that differ. It passes when a whole language folder is gone,
because it only compares the languages that are there. This script covers that case:

- the default folder and each language folder in LANGUAGES exist;
- for each language folder, the names in its strings*.xml files together are the same set as the
  names in the default strings*.xml files that are not marked translatable="false".

The default folder itself is not compared: it also holds the strings that are not translated.
"""

import sys
import xml.etree.ElementTree as ET
from pathlib import Path

RES = Path(__file__).resolve().parent.parent / "app" / "src" / "main" / "res"
DEFAULT = "values"
LANGUAGES = ["values-ja", "values-ko", "values-b+zh+Hans"]
KINDS = ("string", "plurals", "string-array")


def names(folder: Path, translatable_only: bool) -> set[str]:
    found = set()
    for path in sorted(folder.glob("strings*.xml")):
        for element in ET.parse(path).getroot():
            if element.tag not in KINDS:
                continue
            if translatable_only and element.get("translatable") == "false":
                continue
            found.add(element.get("name"))
    return found


def main() -> int:
    errors = []
    for folder in [DEFAULT, *LANGUAGES]:
        if not (RES / folder).is_dir():
            errors.append(f"missing folder app/src/main/res/{folder}")
    if (RES / DEFAULT).is_dir():
        expected = names(RES / DEFAULT, translatable_only=True)
        for folder in LANGUAGES:
            if not (RES / folder).is_dir():
                continue
            have = names(RES / folder, translatable_only=False)
            for name in sorted(expected - have):
                errors.append(f"{folder}: missing {name}")
            for name in sorted(have - expected):
                errors.append(f"{folder}: {name} is not a translatable string in {DEFAULT}")
    for error in errors:
        print(error, file=sys.stderr)
    if errors:
        return 1
    print(f"{len(LANGUAGES)} language folders match {len(expected)} translatable strings")
    return 0


if __name__ == "__main__":
    sys.exit(main())
