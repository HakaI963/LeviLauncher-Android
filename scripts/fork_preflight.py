#!/usr/bin/env python3
"""Static preflight checks for the AI/MCP fork of LeviLauncher.

Runs before Gradle in .github/workflows/fork-build.yml, and locally with:

    python3 scripts/fork_preflight.py

Everything here is static: python3 standard library only, no network, no secrets.
Checks:

  1. R.id.* referenced from fork sources exists as @+id/... under app/src/main/res.
  2. R.layout.* referenced from fork sources has a matching res/layout/<name>.xml
     (this covers setContentView / inflate call sites).
  3. @string/... referenced from the AndroidManifest and from those new layouts
     exists in app/src/main/res/values/strings.xml.
  4. Activities/services the fork code starts with Intent(...) are declared in
     AndroidManifest.xml, and every launcher-owned component the manifest declares
     has a matching source file.
  5. Every ported virtual-display file carries a licence header (the subtree is
     PolyForm Noncommercial, not Apache-2.0).
  6. Every tool name documented in docs/AI_AGENT.md exists in the MCP registry
     under app/src/main/java/org/levimc/launcher/mcp/.

Exit code 0 means pass, 1 means at least one ERROR. WARN/NOTE lines never fail
the build. Set FORK_PREFLIGHT_PATHS (colon separated path fragments) to treat
additional files as "fork sources" without editing this script.
"""

from __future__ import annotations

import os
import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
APP = ROOT / "app"
MAIN = APP / "src" / "main"
RES = MAIN / "res"
SRC = MAIN / "java"
MANIFEST = MAIN / "AndroidManifest.xml"
MCP_DIR = SRC / "org" / "levimc" / "launcher" / "mcp"
DOC = ROOT / "docs" / "AI_AGENT.md"
VDISPLAY_TREE = ROOT / "third_party" / "android-virtual-screen"

DEFAULT_NAMESPACE = "org.levimc.launcher"

ANDROID_NS = "http://schemas.android.com/apk/res/android"
TOOLS_NS = "http://schemas.android.com/tools"

SOURCE_SUFFIXES = (".java", ".kt")

# Path fragments that mark a source file as belonging to the fork's new code.
FORK_PATH_SEGMENTS = (
    "/org/levimc/launcher/mcp/",
    "/org/levimc/launcher/core/gamebridge/",
    "/vdisplay/",
    "/virtualdisplay/",
    "/virtual_display/",
    "/virtualscreen/",
    "/aidisplay/",
)
# File name prefixes that mark a source file as fork code even outside those packages.
FORK_NAME_PREFIXES = ("Mcp", "VDisplay", "VirtualDisplay", "VirtualScreen", "GameBridge")

# Ids/layouts provided by AndroidX or Material; extend only for real false positives.
ID_ALLOWLIST: set = set()
LAYOUT_ALLOWLIST: set = set()

# Components whose android:name points at code we do not own.
EXTERNAL_PREFIXES = (
    "com.discord.",
    "com.microsoft.",
    "com.google.",
    "androidx.",
    "android.",
    "org.jetbrains.",
    "io.ktor.",
)

COMPONENT_TAGS = ("application", "activity", "service", "receiver", "provider")

LICENCE_MARKERS = (
    "polyform",
    "copyright",
    "spdx-license-identifier",
    "licensed under",
    "apache license",
    "mit license",
)
LICENCE_SUFFIXES = (
    ".kt",
    ".java",
    ".kts",
    ".gradle",
    ".xml",
    ".pro",
    ".cpp",
    ".cc",
    ".h",
    ".hpp",
    ".sh",
)

ID_REFERENCE = re.compile(r"R\.id\.([A-Za-z0-9_]+)")
LAYOUT_REFERENCE = re.compile(r"R\.layout\.([A-Za-z0-9_]+)")
STRING_REFERENCE = re.compile(r"@string/([A-Za-z0-9_.]+)")
ANDROID_ID_DEFINITION = re.compile(r"@\+id/([A-Za-z0-9_]+)")
VALUES_ID_DEFINITION = re.compile(r'<item[^>]*type="id"[^>]*name="([A-Za-z0-9_]+)"')
STRING_DEFINITION = re.compile(r'<string[^>]*name="([A-Za-z0-9_]+)"')

INTENT_CALL = re.compile(r"\bIntent\s*\(")
JAVA_CLASS_LITERAL = re.compile(r"((?:[A-Za-z_][A-Za-z0-9_]*\.)*[A-Za-z_][A-Za-z0-9_]*)\.class\b")
KOTLIN_CLASS_LITERAL = re.compile(
    r"((?:[A-Za-z_][A-Za-z0-9_]*\.)*[A-Za-z_][A-Za-z0-9_]*)::class\s*\.\s*java\b"
)

DOC_TOOL_ROW = re.compile(r"^\|\s*`{1,2}([a-z][a-z0-9_]*)`{1,2}\s*\|")

# Tool names are declared in exactly two places, so the scan stays precise:
#   super(manager, "list_mods", ...)                     (AbstractMcpTool subclass)
#   registry.add(new ListPacks(manager, "resource_packs", "list_resource_packs"));
# Everything else in the MCP sources (serverInfo name, capabilities, error codes) is
# not a tool name and must not be collected.
TOOL_DECLARATION = re.compile(r"\bsuper\s*\(\s*[A-Za-z_][A-Za-z0-9_]*\s*,")
TOOL_REGISTRATION = re.compile(r"\bregistry\s*\.\s*add\s*\(\s*new\b")
TOOL_STRING_LITERAL = re.compile(r"\"([a-z][a-z0-9_]{2,})\"")

# Gates that are advisory while the port is still landing. Flip to True to make them
# fail the build; the Lead owns that decision.
STRICT_DOC_TOOL_MISMATCH = False
STRICT_LICENCE_HEADERS = False

ERRORS: list = []
WARNINGS: list = []
NOTES: list = []


def error(message: str) -> None:
    ERRORS.append(message)


def warn(message: str) -> None:
    WARNINGS.append(message)


def note(message: str) -> None:
    NOTES.append(message)


def rel(path: Path) -> str:
    try:
        return path.relative_to(ROOT).as_posix()
    except ValueError:
        return path.as_posix()


def read_text(path: Path) -> str:
    return path.read_text(encoding="utf-8", errors="replace")


def line_number(text: str, offset: int) -> int:
    return text.count("\n", 0, offset) + 1


def iter_sources(directory: Path):
    if not directory.is_dir():
        return
    for path in sorted(directory.rglob("*")):
        if path.is_file() and path.suffix in SOURCE_SUFFIXES:
            yield path


def is_fork_source(path: Path) -> bool:
    posix = path.as_posix()
    extra = os.environ.get("FORK_PREFLIGHT_PATHS", "")
    for token in extra.split(":"):
        token = token.strip()
        if token and token in posix:
            return True
    if "/app/src/noDiscord/" in posix:
        return True
    for segment in FORK_PATH_SEGMENTS:
        if segment in posix:
            return True
    return path.name.startswith(FORK_NAME_PREFIXES)


def collect_resources():
    """Return (ids, strings, layouts) defined by app/src/main/res."""
    ids = set()
    strings = set()
    layouts = {}
    if not RES.is_dir():
        error("app/src/main/res is missing; cannot verify resource references.")
        return ids, strings, layouts
    for path in sorted(RES.rglob("*.xml")):
        text = read_text(path)
        for match in ANDROID_ID_DEFINITION.finditer(text):
            ids.add(match.group(1))
        for match in VALUES_ID_DEFINITION.finditer(text):
            ids.add(match.group(1))
        if path.parent.name.startswith("values"):
            for match in STRING_DEFINITION.finditer(text):
                strings.add(match.group(1))
        if path.parent.name.startswith("layout"):
            layouts.setdefault(path.stem, path)
    return ids, strings, layouts


def check_references(ids, layouts) -> None:
    """Checks 1 and 2: R.id and R.layout references from fork sources."""
    for path in iter_sources(SRC):
        if not is_fork_source(path):
            continue
        text = read_text(path)
        for match in ID_REFERENCE.finditer(text):
            name = match.group(1)
            if name in ids or name in ID_ALLOWLIST:
                continue
            error(
                "%s:%d: references R.id.%s, but no @+id/%s is defined under "
                "app/src/main/res. Declare the id in the layout that owns the view, "
                "or fix the reference."
                % (rel(path), line_number(text, match.start()), name, name)
            )
        for match in LAYOUT_REFERENCE.finditer(text):
            name = match.group(1)
            if name in layouts or name in LAYOUT_ALLOWLIST:
                continue
            error(
                "%s:%d: references R.layout.%s, but "
                "app/src/main/res/layout/%s.xml does not exist. Add the layout "
                "(including its ids and strings) or fix the reference."
                % (rel(path), line_number(text, match.start()), name, name)
            )


def check_string_of_file(path: Path, strings) -> None:
    text = read_text(path)
    for match in STRING_REFERENCE.finditer(text):
        name = match.group(1)
        if name in strings:
            continue
        error(
            "%s:%d: references @string/%s, but it is not defined in "
            "app/src/main/res/values/strings.xml. Add "
            '<string name="%s">...</string> there.'
            % (rel(path), line_number(text, match.start()), name, name)
        )


def check_strings(strings, layouts) -> None:
    """Check 3: @string references from new layouts and from the manifest."""
    used_layouts = set()
    for path in iter_sources(SRC):
        if not is_fork_source(path):
            continue
        text = read_text(path)
        for match in LAYOUT_REFERENCE.finditer(text):
            used_layouts.add(match.group(1))
    for name in sorted(used_layouts):
        layout = layouts.get(name)
        if layout is None:
            continue  # already reported by check_references
        check_string_of_file(layout, strings)
    if MANIFEST.is_file():
        check_string_of_file(MANIFEST, strings)


def namespace_from_gradle() -> str:
    for name in ("build.gradle", "build.gradle.kts"):
        path = APP / name
        if not path.is_file():
            continue
        match = re.search(
            r"namespace\s*(?:=\s*)?['\"]([^'\"]+)['\"]", read_text(path)
        )
        if match:
            return match.group(1)
    note(
        "could not read the Gradle namespace from app/build.gradle; "
        "falling back to %s for manifest component names." % DEFAULT_NAMESPACE
    )
    return DEFAULT_NAMESPACE


def parse_manifest():
    if not MANIFEST.is_file():
        error("app/src/main/AndroidManifest.xml is missing.")
        return None
    try:
        return ET.parse(MANIFEST).getroot()
    except ET.ParseError as exc:
        error("app/src/main/AndroidManifest.xml is not valid XML: %s" % exc)
        return None


def android_attr(element, name: str):
    return element.get("{%s}%s" % (ANDROID_NS, name))


def declared_components(root, namespace: str):
    declared = {}
    for element in root.iter():
        tag = element.tag.split("}")[-1]
        if tag not in COMPONENT_TAGS:
            continue
        name = android_attr(element, "name")
        if not name:
            continue
        if name.startswith("."):
            fqn = namespace + name
        elif "." not in name:
            fqn = namespace + "." + name
        else:
            fqn = name
        declared.setdefault(fqn, element)
    return declared


def module_source_roots():
    roots = []
    if not ROOT.is_dir():
        return roots
    for child in sorted(ROOT.iterdir()):
        if not child.is_dir():
            continue
        for leaf in ("java", "kotlin"):
            candidate = child / "src" / "main" / leaf
            if candidate.is_dir():
                roots.append(candidate)
    return roots


CLASS_INDEX = None


def class_index():
    """Map fully qualified class name -> source file (Kotlin file names vary)."""
    global CLASS_INDEX
    if CLASS_INDEX is not None:
        return CLASS_INDEX
    index = {}
    seen = set()
    for root in [SRC] + module_source_roots():
        for path in iter_sources(root):
            if path in seen:
                continue
            seen.add(path)
            text = read_text(path)
            package_match = re.search(r"^\s*package\s+([A-Za-z0-9_.]+)", text, re.MULTILINE)
            package = package_match.group(1) if package_match else ""
            prefix = package + "." if package else ""
            index.setdefault(prefix + path.stem, path)
            for match in re.finditer(
                r"\b(?:class|interface|object)\s+([A-Za-z_][A-Za-z0-9_]*)", text
            ):
                index.setdefault(prefix + match.group(1), path)
    CLASS_INDEX = index
    return index


def class_source_exists(fqn: str):
    return class_index().get(fqn)


def intent_target(window: str):
    best = None
    for pattern in (JAVA_CLASS_LITERAL, KOTLIN_CLASS_LITERAL):
        match = pattern.search(window)
        if match and (best is None or match.start() < best[0]):
            best = (match.start(), match.group(1))
    return None if best is None else best[1]


def resolve_class_name(path: Path, simple: str, text: str) -> str:
    if "." in simple:
        return simple
    package_match = re.search(r"^\s*package\s+([A-Za-z0-9_.]+)", text, re.MULTILINE)
    package = package_match.group(1) if package_match else ""
    import_pattern = re.compile(
        r"^\s*import\s+([A-Za-z0-9_.]+)\.%s\s*;?\s*$" % re.escape(simple), re.MULTILINE
    )
    import_match = import_pattern.search(text)
    if import_match:
        return import_match.group(1) + "." + simple
    if package:
        return package + "." + simple
    return simple


def check_manifest_components() -> None:
    """Check 4: manifest <-> code agreement for components."""
    root = parse_manifest()
    if root is None:
        return
    namespace = namespace_from_gradle()
    declared = declared_components(root, namespace)

    for fqn, element in sorted(declared.items()):
        if fqn.startswith(EXTERNAL_PREFIXES):
            continue
        if element.get("{%s}node" % TOOLS_NS) == "remove":
            continue
        if class_source_exists(fqn) is None:
            error(
                "app/src/main/AndroidManifest.xml declares %s, but no Java/Kotlin "
                "source defines it. Add the class, or remove the manifest entry."
                % fqn
            )

    for path in iter_sources(SRC):
        if not is_fork_source(path):
            continue
        text = read_text(path)
        for match in INTENT_CALL.finditer(text):
            window = text[match.end():match.end() + 400]
            target = intent_target(window)
            if target is None:
                continue
            fqn = resolve_class_name(path, target, text)
            if not fqn.startswith(namespace + "."):
                continue
            if fqn in declared:
                continue
            if class_source_exists(fqn) is None:
                continue  # a missing class is a compile error, not a manifest one
            error(
                "%s:%d: starts %s through an Intent, but AndroidManifest.xml does "
                'not declare it. Add <activity android:name="%s" '
                'android:exported="false" .../> (or <service .../>) inside <application>.'
                % (rel(path), line_number(text, match.start()), fqn, fqn)
            )


def check_vdisplay_licences() -> None:
    """Check 5: every ported virtual-display file keeps its licence header."""
    candidates = []
    if VDISPLAY_TREE.is_dir():
        for path in sorted(VDISPLAY_TREE.rglob("*")):
            if path.is_file() and path.suffix in LICENCE_SUFFIXES:
                candidates.append(path)
    else:
        note(
            "third_party/android-virtual-screen/ is not present; skipping its "
            "licence header check."
        )
    for root in (SRC, MAIN / "cpp", MAIN / "res"):
        if not root.is_dir():
            continue
        for path in sorted(root.rglob("*")):
            if not path.is_file() or path.suffix not in LICENCE_SUFFIXES:
                continue
            lowered = path.as_posix().lower()
            if "vdisplay" in lowered or "virtualscreen" in lowered or "virtual_display" in lowered:
                candidates.append(path)
    for path in sorted(set(candidates)):
        lines = read_text(path).splitlines()[:40]
        head = "\n".join(lines).lower()
        if any(marker in head for marker in LICENCE_MARKERS):
            continue
        report = error if STRICT_LICENCE_HEADERS else warn
        report(
            "%s: ported virtual-display file has no licence header. Add the "
            "upstream PolyForm Noncommercial 1.0.0 header (see "
            "third_party/android-virtual-screen/LICENSE and THIRD_PARTY_NOTICES) "
            "before committing."
            % rel(path)
        )


def documented_tool_names():
    if not DOC.is_file():
        return None
    names = set()
    inside = False
    for line in read_text(DOC).splitlines():
        if line.startswith("## "):
            inside = "tool reference" in line[3:].strip().lower()
            continue
        if not inside:
            continue
        match = DOC_TOOL_ROW.match(line)
        if match:
            names.add(match.group(1))
    return names


def registry_tool_names():
    files = list(iter_sources(MCP_DIR))
    if not files:
        return None
    names = set()
    for path in files:
        for line in read_text(path).splitlines():
            if TOOL_DECLARATION.search(line):
                # super(manager, "list_mods", ...) or super(manager, c ? "enable_mod" : "disable_mod", ...)
                names.update(TOOL_STRING_LITERAL.findall(line))
            elif TOOL_REGISTRATION.search(line):
                # registry.add(new ListPacks(manager, "resource_packs", "list_resource_packs"));
                # only the last literal is the tool name, the earlier ones are constructor data
                found = TOOL_STRING_LITERAL.findall(line)
                if found:
                    names.add(found[-1])
    return names


def check_documented_tools() -> None:
    """Check 6: docs/AI_AGENT.md tool names must exist in the MCP registry."""
    report = error if STRICT_DOC_TOOL_MISMATCH else warn
    documented = documented_tool_names()
    if documented is None:
        note("docs/AI_AGENT.md is not present; skipping the tool-name check.")
        return
    if not documented:
        report(
            "docs/AI_AGENT.md has no tool rows under its 'Tool reference' heading. "
            "Keep that section as a markdown table whose first column is the tool "
            "name in backticks, e.g. | `app_status` | - | ... |."
        )
        return
    registry = registry_tool_names()
    if registry is None:
        note(
            "%s is not present yet; skipping the tool-name check."
            % rel(MCP_DIR)
        )
        return
    if not registry:
        report(
            "could not extract any tool name from %s. The preflight reads "
            "'super(manager, \"<name>\"' declarations and 'registry.add(new ...)' "
            "registrations; update TOOL_DECLARATION in scripts/fork_preflight.py "
            "to match the registry."
            % rel(MCP_DIR)
        )
        return
    missing = sorted(documented - registry)
    if missing:
        report(
            "docs/AI_AGENT.md documents tools that the MCP registry does not "
            "define: %s. Remove them from the tool reference (or move them to the "
            "'planned' table) or register them under %s."
            % (", ".join(missing), rel(MCP_DIR))
        )
    undocumented = sorted(registry - documented)
    if undocumented:
        warn(
            "the MCP registry defines tools that docs/AI_AGENT.md does not list: %s."
            % ", ".join(undocumented)
        )


def main() -> int:
    ids, strings, layouts = collect_resources()
    check_references(ids, layouts)
    check_strings(strings, layouts)
    check_manifest_components()
    check_vdisplay_licences()
    check_documented_tools()

    for message in NOTES:
        print("NOTE: %s" % message)
    for message in WARNINGS:
        print("WARN: %s" % message)
    if ERRORS:
        for message in ERRORS:
            print("ERROR: %s" % message)
        print("")
        print("preflight: FAILED with %d error(s)." % len(ERRORS))
        return 1
    print("preflight: OK (manifest, resources, licences, docs).")
    return 0


if __name__ == "__main__":
    sys.exit(main())
