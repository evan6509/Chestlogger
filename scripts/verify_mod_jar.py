#!/usr/bin/env python3
"""Verify that the release contains the installable mod with the selected version."""

import json
import os
from pathlib import Path
import sys
from zipfile import ZipFile

from jvm_class import inspect_class
from release_version import parse_version, properties


ROOT = Path(__file__).resolve().parents[1]
TARGETS = json.loads((ROOT / "targets.json").read_text())
RESOURCES = ROOT / "src/main/resources"
COMMAND_MIXIN = "com/chestlogger/mixin/StorageCommandMixin.class"
OPERATION = "Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;"


def verify_contents(jar, names, metadata, target):
    # The archive cannot define its own required entrypoints, mixins or class inventory.
    source = json.loads((RESOURCES / "fabric.mod.json").read_text())
    for field in ("schemaVersion", "environment", "entrypoints", "mixins"):
        # JSON true and 1.0 compare equal to the integer schema version in Python.
        if type(metadata.get(field)) is not type(source[field]) or metadata[field] != source[field]:
            raise ValueError(f"JAR field {field} does not match fabric.mod.json")
    required = {"LICENSE", "NOTICE", COMMAND_MIXIN}
    required.update(name.replace(".", "/") + ".class" for name in source["entrypoints"]["main"])
    for config in source["mixins"]:
        mixins = json.loads((RESOURCES / config).read_text())
        if config not in names or json.loads(jar.read(config)) != mixins:
            raise ValueError(f"JAR mixin configuration does not match {config}")
        required.update((mixins["package"] + "." + name).replace(".", "/") + ".class"
                        for name in mixins["mixins"])

    # Match build.gradle's target-specific source set and Commands.performCommand ABI.
    legacy = target in ("26.2", "26.3")
    family = "mc26.2" if legacy else "mc26.4"
    roots = [ROOT / "src/main/java", ROOT / f"src/{family}/main/java"]
    arguments = ("Lcom/mojang/brigadier/ParseResults;" if legacy else
                 "Lnet/minecraft/commands/CommandSourceStack;Lnet/minecraft/commands/ParseBox$Result;")
    expected_handler = (f"({arguments}Ljava/lang/String;{OPERATION})V", not legacy)
    for root in roots:
        required.update(path.relative_to(root).with_suffix(".class").as_posix()
                        for path in root.rglob("*.java"))

    # CONSTANT_Class entries include nested helpers that have no separate source file.
    for filename in sorted(names):
        if not filename.startswith("com/chestlogger/") or not filename.endswith(".class"):
            continue
        references, methods = inspect_class(jar.read(filename), filename)
        required.update(name + ".class" for name in references if name.startswith("com/chestlogger/"))
        if filename == COMMAND_MIXIN:
            handlers = [(desc, static) for name, desc, static in methods if name == "chestlogger$command"]
            if handlers != [expected_handler]:
                raise ValueError(f"Wrong StorageCommandMixin handler for Minecraft {target}: {handlers}")
        if filename == "com/chestlogger/ChestLoggerCsv.class" and ("onInitialize", "()V", False) not in methods:
            raise ValueError("Missing ChestLoggerCsv.onInitialize entrypoint")
    missing = required - names
    if missing:
        raise ValueError(f"Missing release files: {sorted(missing)}")


def verify(directory, version=None, target=None, *, combined=False):
    target = target or os.environ.get("CHESTLOGGER_TARGET", "26.2")
    if target not in TARGETS:
        raise ValueError(f"Unsupported Minecraft target: {target}")
    props = properties()
    version = version or os.environ.get("CHESTLOGGER_VERSION", props["mod_version"])
    parse_version(version)
    full_version = f"{version}+mc{target}"
    filename = f"chestlogger-csv-{full_version}.jar"
    jars = [path for path in Path(directory).glob("*.jar") if not path.name.endswith("-sources.jar")]
    if combined:
        jars = [path for path in jars if path.name == filename]
    if len(jars) != 1 or jars[0].name != filename:
        raise ValueError(f"Expected one installable JAR named {filename}; found {jars}")
    with ZipFile(jars[0]) as jar:
        if jar.testzip() is not None:
            raise ValueError("JAR failed its ZIP integrity check")
        names = set(jar.namelist())
        if len(names) != len(jar.infolist()):
            raise ValueError("Duplicate entries in release JAR")
        if "fabric.mod.json" not in names:
            raise ValueError("Missing fabric.mod.json")
        metadata = json.loads(jar.read("fabric.mod.json"))
        if metadata["id"] != "chestlogger_csv" or metadata["version"] != full_version:
            raise ValueError("JAR mod identity or embedded version does not match this build")
        if metadata["depends"]["minecraft"] != target:
            raise ValueError("JAR Minecraft dependency does not match this build")
        expected = {"minecraft": target, "fabricloader": ">=" + TARGETS[target]["loader"],
                    "fabric-api": ">=" + TARGETS[target]["api_min"], "java": ">=25"}
        if metadata["depends"] != expected:
            raise ValueError("JAR dependency constraints do not match the pinned target")
        if any("test" in name.lower() for name in names):
            raise ValueError("Test classes or resources are included in the installable JAR")
        verify_contents(jar, names, metadata, target)
    return jars[0], metadata


def verify_all(directory, version=None):
    version = version or os.environ.get("CHESTLOGGER_VERSION", properties()["mod_version"])
    expected = {f"chestlogger-csv-{version}+mc{target}.jar" for target in TARGETS}
    actual = {p.name for p in Path(directory).glob("*.jar") if not p.name.endswith("-sources.jar")}
    if actual != expected:
        raise ValueError(f"Expected exact target set {sorted(expected)}; found {sorted(actual)}")
    return [verify(directory, version, target, combined=True) for target in TARGETS]


def main():
    if len(sys.argv) > 1 and sys.argv[1] in ("--all", "--pair"):
        for jar, metadata in verify_all(sys.argv[2]):
            print(f"Verified {jar} (mod version {metadata['version']})")
        return
    target = os.environ.get("CHESTLOGGER_TARGET", "26.2")
    jar, metadata = verify(sys.argv[1] if len(sys.argv) > 1 else f"build/{target}/libs")
    if "GITHUB_OUTPUT" in os.environ:
        with open(os.environ["GITHUB_OUTPUT"], "a") as output:
            output.write(f"jar={jar.as_posix()}\n")
    print(f"Verified {jar} (mod version {metadata['version']})")


if __name__ == "__main__":
    main()
