"""Validate the server edition when preparing or checking a combined release."""
import os
from pathlib import Path
import re
from zipfile import ZipFile

from jvm_class import inspect_class


ROOT = Path(__file__).resolve().parents[1]
PLUGIN = ROOT / "server-plugin/src"
FILENAME = "chestlogger-csv-server.jar"
ENTRYPOINT = "com/chestlogger/plugin/ChestLogger.class"


def verify_server_plugin(archive):
    names = set(archive.namelist())
    if len(names) != len(archive.infolist()) or archive.testzip() or "plugin.yml" not in names:
        raise ValueError("Invalid or duplicate server plugin entries")

    # Gradle only substitutes the plugin version. Check the full descriptor so a
    # second YAML key cannot override the expected name or main class.
    template = (PLUGIN / "main/resources/plugin.yml").read_text()
    version = os.environ.get("CHESTLOGGER_VERSION", "")
    revision = os.environ.get("GITHUB_SHA", "")
    if not re.fullmatch(r"[0-9]+[.][0-9]+[.][0-9]+", version) or not re.fullmatch(r"[0-9a-f]{40}", revision):
        raise ValueError("Missing or invalid plugin version or revision")
    if template.replace("${version}", f"{version}+{revision}") != archive.read("plugin.yml").decode():
        raise ValueError("Server plugin descriptor mismatch, check plugin.yml, version or revision")

    required = {ENTRYPOINT}
    # The plugin packages its own sources, the Paper adapter and the shared CSV package.
    for root, package in ((PLUGIN / "main/java", "plugin"), (PLUGIN / "paper/java", "plugin"),
                          (ROOT / "src/main/java", "csv")):
        required.update(source.relative_to(root).with_suffix(".class").as_posix()
                        for source in (root / "com/chestlogger" / package).glob("*.java"))
    for filename in sorted(names):
        if not filename.startswith("com/chestlogger/") or not filename.endswith(".class"):
            continue
        parent = "org/bukkit/plugin/java/JavaPlugin" if filename == ENTRYPOINT else None
        references, methods = inspect_class(archive.read(filename), filename, expected_superclass=parent)
        required.update(name + ".class" for name in references if name.startswith("com/chestlogger/"))
        if filename == ENTRYPOINT and ("onEnable", "()V", False) not in methods:
            raise ValueError("Missing ChestLogger.onEnable entrypoint")
    missing = required - names
    if missing:
        raise ValueError(f"Missing server plugin classes: {sorted(missing)}")


def server_assets(directory):
    # Standalone Fabric packaging and historical releases use the original set.
    if os.environ.get("INCLUDE_SERVER_PLUGIN") != "true":
        return []
    path = Path(directory) / FILENAME
    if path.is_symlink() or not path.is_file():
        raise ValueError(f"Missing server plugin {path}")
    with ZipFile(path) as archive:
        verify_server_plugin(archive)
    return [path]
