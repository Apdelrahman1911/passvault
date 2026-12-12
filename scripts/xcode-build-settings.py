"""Resolve PassVault's Xcode build settings from the project file without Xcode.

    python3 -I scripts/xcode-build-settings.py PROJECT.xcodeproj TARGET CONFIGURATION [NAME=VALUE ...]

Prints "NAME = VALUE" lines like `xcodebuild -showBuildSettings` for the subset of
settings PassVault declares: the project-level configuration (with its base .xcconfig),
then the target-level configuration, then command-line overrides; $(NAME) and
$(inherited) references are expanded. Used on ubuntu-24.04 where no Xcode exists.
"""
import re
import sys
from pathlib import Path

TOKEN = re.compile(r'\s*(?:(/\*.*?\*/)|(//[^\n]*)|("(?:\\.|[^"\\])*")|([{}();=,])|([^\s{}();=,"]+))', re.S)


def tokens(text):
    position = 0
    while position < len(text):
        match = TOKEN.match(text, position)
        if not match or match.end() == position:
            if text[position:].strip():
                raise ValueError(f"unparseable pbxproj near offset {position}")
            return
        position = match.end()
        comment, line, quoted, punct, bare = match.groups()
        if comment or line:
            continue
        if quoted is not None:
            yield "s", bytes(quoted[1:-1], "utf-8").decode("unicode_escape")
        elif punct is not None:
            yield "p", punct
        elif bare is not None:
            yield "s", bare


def parse(stream):
    kind, value = next(stream)
    if (kind, value) == ("p", "{"):
        result = {}
        while True:
            kind, key = next(stream)
            if (kind, key) == ("p", "}"):
                return result
            assert next(stream) == ("p", "=")
            result[key] = parse(stream)
            assert next(stream) == ("p", ";")
    if (kind, value) == ("p", "("):
        result = []
        while True:
            peek = next(stream)
            if peek == ("p", ")"):
                return result
            result.append(parse(_chain(peek, stream)))
            separator = next(stream)
            if separator == ("p", ")"):
                return result
            assert separator == ("p", ",")
    return value


def _chain(first, rest):
    yield first
    yield from rest


def xcconfig(path):
    values = {}
    if path.is_file():
        for line in path.read_text().splitlines():
            line = line.split("//", 1)[0].strip()
            if "=" in line and not line.startswith("#"):
                key, value = line.split("=", 1)
                values[key.strip()] = value.strip()
    return values


def render(value):
    return " ".join(value) if isinstance(value, list) else value


def main():
    project, target_name, configuration, *overrides = sys.argv[1:]
    project = Path(project)
    text = (project / "project.pbxproj").read_text(encoding="utf-8")
    text = text.split("\n", 1)[1] if text.startswith("// !$*UTF8*$!") else text
    root = parse(tokens(text))
    objects = root["objects"]
    project_object = objects[root["rootObject"]]

    def pick(list_id):
        for config_id in objects[list_id]["buildConfigurations"]:
            config = objects[config_id]
            if config["name"] == configuration:
                return config
        raise SystemExit(f"Missing configuration {configuration}")

    target = next(objects[t] for t in project_object["targets"] if objects[t].get("name") == target_name)
    layers = []
    project_config = pick(project_object["buildConfigurationList"])
    base = project_config.get("baseConfigurationReference")
    if base:
        layers.append(xcconfig(project.parent / _path(objects, base)))
    elif project_config.get("baseConfigurationReferenceRelativePath"):
        anchor = objects.get(project_config.get("baseConfigurationReferenceAnchor"), {})
        folder = anchor.get("path", "")
        layers.append(xcconfig(project.parent / folder / project_config["baseConfigurationReferenceRelativePath"]))
    layers.append({k: render(v) for k, v in project_config["buildSettings"].items()})
    layers.append({k: render(v) for k, v in pick(target["buildConfigurationList"])["buildSettings"].items()})
    layers.append(dict(item.split("=", 1) for item in overrides))
    settings = {"CONFIGURATION": configuration, "TARGET_NAME": target_name, "PRODUCT_NAME": target_name}
    for layer in layers:
        for key, value in layer.items():
            settings[key] = value.replace("$(inherited)", settings.get(key, "")).strip()

    def expand(value, depth=0):
        if depth > 10:
            return value
        return re.sub(r"\$\(([A-Za-z0-9_]+)\)", lambda m: expand(settings.get(m.group(1), ""), depth + 1), value)

    for key in sorted(settings):
        print(f"    {key} = {expand(settings[key])}")


def _path(objects, ref):
    item = objects[ref]
    return item.get("path", "")


if __name__ == "__main__":
    main()
