"""Compare Gradle's declared edges with the source packages used in production."""
from collections import defaultdict
from graphlib import CycleError, TopologicalSorter
from pathlib import Path
import re
import sys

ROOT = Path(__file__).resolve().parent.parent
PREFIX = "com.visionassistant"
EXPECTED = {
    "app": {"application", "presentation", "infrastructure-android"},
    "presentation": {"application", "domain"},
    "application": {"domain"},
    "infrastructure-android": {"application", "domain", "infrastructure-native"},
    "infrastructure-native": set(),
    "domain": set(),
}
PACKAGE = re.compile(r"(?m)^\s*package\s+([\w.]+)")
REFERENCE = re.compile(r"\bcom\.visionassistant(?:\.[\w*]+)+")
NON_CODE = re.compile(r'""".*?"""|"(?:\\.|[^"\\])*"|/\*.*?\*/|//[^\n]*', re.S)


def require(condition, message):
    if not condition:
        raise SystemExit(message)


def acyclic(graph, label):
    try:
        tuple(TopologicalSorter(graph).static_order())
    except CycleError as cycle:
        raise SystemExit(f"{label} cycle: " + " -> ".join(cycle.args[1])) from cycle


PRODUCTION = ("main", "debug", "release")
HOST_TESTS = ("test", "testDebug", "testRelease")
TEST_ONLY = ("androidTest", "testFixtures", "measurement")
# Only these sources may use packages that have no production counterpart.
TEST_NAMESPACES = {
    ("app", "androidTest"): {PREFIX, PREFIX + ".e2e", PREFIX + ".measurement"},
    ("app", "measurement"): {PREFIX + ".e2e", PREFIX + ".measurement"},
    ("application", "testFixtures"): {PREFIX + ".application.fixture"},
}
NAMESPACES = {
    "app": PREFIX,
    "domain": PREFIX + ".domain",
    "application": PREFIX + ".application",
    "presentation": PREFIX + ".presentation",
    "infrastructure-android": PREFIX + ".infrastructure.android",
    "infrastructure-native": PREFIX + ".infrastructure.nativeapi",
}
LAYERS = {
    "application": {"api", "port", "bootstrap", "startup", "settings", "workspace", "mode"},
    "presentation": {"shell", "setup", "home", "settings", "workspace", "guidance",
                     "accessibility", "input", "design"},
}


def sources(modules, variants=PRODUCTION):
    for module in modules:
        for source_set in variants:
            root = ROOT / module / "src" / source_set
            for path in sorted(root.rglob("*")):
                if path.suffix in (".kt", ".java") and path.is_file():
                    yield module, path, NON_CODE.sub(" ", path.read_text(encoding="utf-8-sig"))


def verify_native_boundary():
    cpp = ROOT / "infrastructure-native/src/main/cpp"
    include = re.compile(r'(?m)^\s*#\s*include\s*["<]([^">]+)[">]')

    def dependencies(source):
        visited, pending = set(), [source]
        while pending:
            path = pending.pop()
            if path not in visited:
                visited.add(path)
                for header in include.findall(path.read_text(encoding="utf-8")):
                    for base in (path.parent, cpp):
                        candidate = (base / header).resolve()
                        if candidate.is_relative_to(cpp) and candidate.is_file():
                            pending.append(candidate)
                            break
        return {file.name for file in visited}

    for name in ("jni_vision", "jni_vlm"):
        require("piper_tts.h" not in dependencies(cpp / "jni" / (name + ".cpp")),
                f"{name} must not depend on Piper")
    require("piper_tts.h" in dependencies(cpp / "jni/jni_speech.cpp"),
            "Missing Piper include on the speech side")


def verify_layout(module, path, package):
    src = path.relative_to(ROOT / module / "src")
    variant = src.parts[0]
    language = "kotlin" if path.suffix == ".kt" else "java"
    expected = Path(variant, language, *package.split("."), path.name)
    require(src == expected, f"Expected {module}/src/{expected}, got {src}")
    if variant in TEST_ONLY:
        allowed = TEST_NAMESPACES.get((module, variant), set())
        require(package in allowed, f"Unexpected {variant} package: {path}")
        return
    if module == "infrastructure-native" and package == PREFIX + ".data.nativebridge":
        # The fully qualified name is part of the exported JNI ABI.
        require(variant in HOST_TESTS or path.name == "NativeJniBridge.kt", f"Exposed JNI internals: {path}")
        return
    namespace = NAMESPACES[module]
    require(package == namespace or package.startswith(namespace + "."), f"Unexpected namespace: {path}")
    if module == "app":
        require(package == namespace, f"Only the Android entry points belong in :app: {path}")
    if module in LAYERS:
        layer = package.removeprefix(namespace).lstrip(".").split(".")[0]
        require(layer in LAYERS[module], f"Unexpected {module} layer: {path}")


def verify_tests(owners):
    host_count = 0
    separate_count = 0
    for module, file, code in sources(EXPECTED, HOST_TESTS + TEST_ONLY):
        found = PACKAGE.search(code)
        require(found, f"Missing test package: {file}")
        verify_layout(module, file, found[1])
        variant = file.relative_to(ROOT / module / "src").parts[0]
        if variant in HOST_TESTS:
            require(owners.get(found[1]) == module, f"Test outside a production package: {file}")
            host_count += 1
        else:
            separate_count += 1
    print(f"{host_count} host test files match production packages, "
          f"{separate_count} instrumentation and fixture files checked separately")


def verify(declared):
    verify_native_boundary()
    require(declared == EXPECTED, f"Module dependency drift\nExpected: {EXPECTED}\nActual: {declared}")
    acyclic(declared, "Gradle")
    packages, owners, source_files = defaultdict(set), {}, []
    for module, path, code in sources(declared):
        match = PACKAGE.search(code)
        require(match, f"Missing package in {path}")
        package = match.group(1)
        verify_layout(module, path, package)
        require(owners.setdefault(package, module) == module, f"Split package {package}: {path}")
        packages[package]
        source_files.append((module, package, path, code[match.end():]))
    verify_tests(owners)
    modes = {p.split(".")[4] for p in packages if p.startswith(PREFIX + ".application.mode.")}
    require(modes == {"scene", "vqa", "ocr", "sign", "finder", "currency"}, f"Unexpected modes: {modes}")
    # R is generated by AGP in each Android library namespace, not by the host application.
    for module in declared:
        script = (ROOT / module / "build.gradle.kts").read_text("utf-8")
        namespace = re.search(r'(?m)^\s*namespace\s*=\s*"([\w.]+)"', script)
        if namespace:
            require(owners.setdefault(namespace[1], module) == module, f"Shared namespace: {namespace[1]}")
    known = sorted(owners, key=len, reverse=True)
    used = {module: set() for module in declared}
    for module, package, path, code in source_files:
        require(not re.search(r"\bcom\.visionassistant\.(?:(?:demo|e2e|measurement)|application\.fixture)\.", code),
                f"Production source references a test-only package: {path}")
        if module != "infrastructure-native":
            require(not re.search(r"\bNativeJniBridge\b|\.data\.nativebridge\.", code),
                    f"Use the native facade in {path}")
        if module in ("domain", "application"):
            require(not re.search(r"\b(?:android|androidx)\.", code), f"Android reference in {path}")
        for ref in set(REFERENCE.findall(code)):
            target = next((name for name in known if ref.startswith(name + ".")), None)
            require(target, f"Unknown internal reference {ref} in {path}")
            if target != package:
                packages[package].add(target)
            owner = owners[target]
            if owner != module:
                require(owner in declared[module], f"Forbidden edge {module} -> {owner} ({ref} in {path})")
                used[module].add(owner)
        if module in ("app", "presentation") or package == PREFIX + ".application.api":
            require(not re.search(r"\bFrameBuffer\b", code), f"Raw frame exposed by {path}")
        if module == "application" and path.name.endswith("Actions.kt"):
            require(not re.search(r"\bScreenStore\b|\bui\.(?:set|edit)\b|\.coordinator\.", code),
                    f"Action bypasses its state transitions: {path}")
        if path.name == "EvidencePromptFormatter.kt":
            require(not re.search(r"\bResultText\b|\.formatVi\(|\.presentation\.", code),
                    "The evidence prompt must not depend on presentation strings")
    require(used == declared, f"Unused project dependency (observed imports: {used})")
    acyclic(packages, "Source package")
    for module in sorted(declared):
        print(f":{module} -> " + ", ".join(":" + dep for dep in sorted(declared[module])))
    print(f"{len(declared)} projects, {sum(map(len, declared.values()))} Gradle edges, "
          f"{len(packages)} production packages, {sum(map(len, packages.values()))} package edges, "
          f"no cycles ({len(source_files)} files)")


if __name__ == "__main__":
    graph = {}
    for item in sys.argv[1:]:
        name, deps = item.split("=", 1)
        graph[name] = set(filter(None, deps.split(",")))
    verify(graph)
