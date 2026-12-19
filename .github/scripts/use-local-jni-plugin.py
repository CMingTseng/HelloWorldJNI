#!/usr/bin/env python3
"""Point the example build at the in-repo plugin (CI cross jobs only).

The examples normally consume org.kmp.jni from JitPack at the last
published test version. The macOS cross-compile jobs must verify the
plugin code in this checkout (which may be newer than the published
version the examples pin), so this script rewrites the CI workspace:

- settings.gradle.kts: drop the JitPack resolutionStrategy and add
  pluginManagement.includeBuild("jni-gradle-plugin");
- app/android-app build scripts: drop the plugin version (an
  included-build plugin is applied without a version).

Only ever run this in a throwaway CI checkout; it edits files in place.
"""

import pathlib
import re
import sys

root = pathlib.Path(__file__).resolve().parents[2]


def drop_block(text: str, header: str) -> str:
    """Remove a `header { ... }` block with brace counting."""
    start = text.index(header)
    brace = text.index("{", start)
    depth = 0
    for i in range(brace, len(text)):
        if text[i] == "{":
            depth += 1
        elif text[i] == "}":
            depth -= 1
            if depth == 0:
                return text[:start] + text[i + 1 :]
    raise ValueError(f"unbalanced braces after {header!r}")


settings = root / "settings.gradle.kts"
text = settings.read_text()
text = drop_block(text, "resolutionStrategy")
text = text.replace(
    "pluginManagement {",
    'pluginManagement {\n    includeBuild("jni-gradle-plugin")',
    1,
)
settings.write_text(text)

for rel in ("app/build.gradle.kts", "android-app/build.gradle.kts"):
    path = root / rel
    text = path.read_text()
    text, count = re.subn(
        r'id\("org\.kmp\.jni"\)\s+version\s+"[^"]+"',
        'id("org.kmp.jni")',
        text,
    )
    if count != 1:
        sys.exit(f"{rel}: expected exactly one org.kmp.jni version, found {count}")
    path.write_text(text)

print("Examples now use the in-repo jni-gradle-plugin (includeBuild).")
