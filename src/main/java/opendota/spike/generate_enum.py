#!/usr/bin/env python3
"""Generate bit labels from a pinned public engine schema, without a hand-written map."""
import pathlib
import re
import sys

source, target = map(pathlib.Path, sys.argv[1:])
entries = re.findall(r"\b(MODIFIER_STATE_[A-Z0-9_]+)\s*=\s*(\d+)", source.read_text())
if not entries:
    raise SystemExit("No modifierstate enum entries in source")
with target.open("w") as stream:
    for name, number in entries:
        if int(number) < 64:
            stream.write(f"{number}\t{name}\n")
