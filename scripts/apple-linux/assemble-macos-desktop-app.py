"""Assemble the unsigned PassVault.app for macOS on a Linux runner.

    python3 -I assemble-macos-desktop-app.py --content DIR --launch launch.json \
        --linux-jdk DIR --mac-jdk DIR --icon icon.icns --out IMAGE_DIR

The layout matches a jpackage 17 macOS app image:

    PassVault.app/Contents/Info.plist, PkgInfo
    PassVault.app/Contents/MacOS/PassVault            jpackageapplauncher from the macOS jdk.jpackage jmod
    PassVault.app/Contents/Resources/PassVault.icns
    PassVault.app/Contents/app/                       release jars, PassVault.cfg, resources/, Skiko dylib
    PassVault.app/Contents/runtime/Contents/Home/     jlink image built from the macOS jmods
    PassVault.app/Contents/runtime/Contents/{Info.plist,MacOS/libjli.dylib}

jlink runs from the Linux JDK of the same Temurin build as the macOS jmods (jlink refuses
any other java.base). Inputs come from :app-desktop:stageMacOsCrossAppContent.
"""
import argparse
import json
import os
import plistlib
import re
import shutil
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

DEFAULT_MODULES = ("java.base", "java.desktop", "java.logging", "jdk.crypto.ec")
ARCH = {"macos-arm64": "arm64", "macos-x64": "x64"}


def fail(message):
    sys.exit(f"macOS app assembly failed: {message}")


def jdk_release(home):
    values = {}
    for line in (home / "release").read_text().splitlines():
        if "=" in line:
            key, value = line.split("=", 1)
            values[key] = value.strip('"')
    return values


def numeric_version(version):
    match = re.match(r"^(\d+)\.(\d+)\.(\d+)", version)
    if not match or int(match.group(1)) == 0:
        fail(f"macOS bundle versions need MAJOR.MINOR.PATCH with MAJOR > 0: {version}")
    return ".".join(match.groups())


def main():
    parser = argparse.ArgumentParser()
    for name in ("content", "launch", "linux-jdk", "mac-jdk", "icon", "out"):
        parser.add_argument(f"--{name}", type=Path, required=True)
    parser.add_argument("--safari-extension", type=Path, default=None)
    args = parser.parse_args()
    launch = json.loads(args.launch.read_text())
    target = launch["target"]
    if target not in ARCH:
        fail(f"unsupported target {target}")
    arch = ARCH[target]
    name = launch["packageName"]

    linux_home = args.linux_jdk
    mac_home = args.mac_jdk / "Contents/Home"
    linux_release, mac_release = jdk_release(linux_home), jdk_release(mac_home)
    if linux_release.get("JAVA_RUNTIME_VERSION") != mac_release.get("JAVA_RUNTIME_VERSION"):
        fail("jlink and the macOS jmods come from different JDK builds")
    if mac_release.get("OS_NAME") != "Darwin" or mac_release.get("OS_ARCH") not in (
            {"arm64": ("aarch64",), "x64": ("x86_64", "amd64")}[arch]):
        fail(f"the macOS JDK does not match {target}")

    app = args.out / f"{name}.app"
    if args.out.exists():
        shutil.rmtree(args.out)
    contents = app / "Contents"
    for directory in ("MacOS", "Resources", "app", "runtime/Contents/MacOS"):
        (contents / directory).mkdir(parents=True)

    # Application jars and resources.
    app_dir = contents / "app"
    source_app = args.content / "app"
    for entry in sorted(source_app.iterdir()):
        target_path = app_dir / entry.name
        if entry.is_dir():
            shutil.copytree(entry, target_path)
        else:
            shutil.copy2(entry, target_path)
    classpath = launch["classpath"]
    for jar in classpath:
        if not (app_dir / jar).is_file():
            fail(f"classpath entry missing: {jar}")

    # Skiko native library next to the jars, as the Compose packager does.
    skiko_name = f"libskiko-macos-{arch}.dylib"
    skiko_jars = [jar for jar in classpath if jar.startswith(f"skiko-awt-runtime-macos-{arch}")]
    if len(skiko_jars) != 1:
        fail(f"expected one skiko-awt-runtime-macos-{arch} jar, found {skiko_jars}")
    with zipfile.ZipFile(app_dir / skiko_jars[0]) as archive:
        members = set(archive.namelist())
        if skiko_name not in members:
            fail(f"{skiko_jars[0]} lacks {skiko_name}")
        for member in (skiko_name, f"{skiko_name}.sha256"):
            if member in members:
                (app_dir / member).write_bytes(archive.read(member))

    # Launcher configuration (jpackage 17 .cfg format).
    java_options = [f"-Djpackage.app-version={numeric_version(launch['version'])}",
                    *launch["jvmArgs"],
                    "-Dcompose.application.configure.swing.globals=true",
                    "-Dcompose.application.resources.dir=$APPDIR/resources",
                    "-Dskiko.library.path=$APPDIR"]
    cfg = ["[Application]"]
    cfg += [f"app.classpath=$APPDIR/{jar}" for jar in classpath]
    cfg += [f"app.mainclass={launch['mainClass']}", "", "[JavaOptions]"]
    cfg += [f"java-options={option}" for option in java_options]
    (app_dir / f"{name}.cfg").write_text("\n".join(cfg) + "\n")

    # Headless MCP secondary launcher configuration (shares the same app jars and runtime).
    mcp_java_options = [
        f"-Djpackage.app-version={numeric_version(launch['version'])}",
        *launch["jvmArgs"],
        "-Djava.awt.headless=true",
    ]
    mcp_cfg = ["[Application]"]
    mcp_cfg += [f"app.classpath=$APPDIR/{jar}" for jar in classpath]
    mcp_cfg += ["app.mainclass=com.passvault.core.mcp.PassVaultMcpMain", "", "[JavaOptions]"]
    mcp_cfg += [f"java-options={option}" for option in mcp_java_options]
    (app_dir / "passvault-mcp.cfg").write_text("\n".join(mcp_cfg) + "\n")

    # Runtime: cross-jlink from the macOS jmods with the Linux jlink of the same build.
    modules = sorted(set(DEFAULT_MODULES) | set(launch["modules"]))
    with tempfile.TemporaryDirectory(prefix="jlink-", dir=args.out) as scratch:
        image = Path(scratch, "runtime")
        subprocess.run([str(linux_home / "bin/jlink"), "--module-path", str(mac_home / "jmods"),
                        "--add-modules", ",".join(modules), "--output", str(image),
                        "--strip-debug", "--no-header-files", "--no-man-pages",
                        "--strip-native-commands"], check=True)
        # The runtime's own libjvm decides it: jlink's generated release file need not repeat
        # the shipped JDK's OS_NAME, but a macOS image always carries a Mach-O libjvm.dylib.
        libjvm = image / "lib/server/libjvm.dylib"
        magic = libjvm.read_bytes()[:4] if libjvm.is_file() else b""
        if magic not in (b"\xcf\xfa\xed\xfe", b"\xca\xfe\xba\xbe"):
            produced = jdk_release(image)
            fail("jlink did not produce a macOS runtime "
                 f"(OS_NAME={produced.get('OS_NAME')!r} OS_ARCH={produced.get('OS_ARCH')!r} "
                 f"libjvm.dylib={'present' if libjvm.is_file() else 'missing'})")
        shutil.move(str(image), contents / "runtime/Contents/Home")

        # Launcher binary from the macOS jdk.jpackage module.
        extracted = Path(scratch, "jpackage")
        subprocess.run([str(linux_home / "bin/jmod"), "extract", "--dir", str(extracted),
                        str(mac_home / "jmods/jdk.jpackage.jmod")], check=True)
        resources = extracted / "classes/jdk/jpackage/internal/resources"
        launcher = resources / "jpackageapplauncher"
        if not launcher.is_file():
            fail("jdk.jpackage lacks the macOS jpackageapplauncher")
        shutil.copyfile(launcher, contents / "MacOS" / name)
        os.chmod(contents / "MacOS" / name, 0o755)
        shutil.copyfile(launcher, contents / "MacOS" / "passvault-mcp")
        os.chmod(contents / "MacOS" / "passvault-mcp", 0o755)
        aux = sorted(path.name for path in resources.glob("libjpackageapplauncher*"))
        for library in aux:
            shutil.copyfile(resources / library, contents / "MacOS" / library)
        print(f"launcher=jpackageapplauncher aux={aux}")

    shutil.copyfile(args.mac_jdk / "Contents/MacOS/libjli.dylib",
                    contents / "runtime/Contents/MacOS/libjli.dylib")
    with (contents / "runtime/Contents/Info.plist").open("wb") as handle:
        plistlib.dump({
            "CFBundleDevelopmentRegion": "English",
            "CFBundleExecutable": "libjli.dylib",
            "CFBundleIdentifier": launch["bundleId"],
            "CFBundleInfoDictionaryVersion": "7.0",
            "CFBundleName": "Java Runtime Image",
            "CFBundlePackageType": "BNDL",
            "CFBundleShortVersionString": "1.0",
            "CFBundleSignature": "????",
            "CFBundleVersion": "1.0",
        }, handle)

    version = numeric_version(launch["version"])
    with (contents / "Info.plist").open("wb") as handle:
        plistlib.dump({
            "LSMinimumSystemVersion": launch["minimumSystemVersion"],
            "CFBundleDevelopmentRegion": "English",
            "CFBundleAllowMixedLocalizations": True,
            "CFBundleExecutable": name,
            "CFBundleIconFile": f"{name}.icns",
            "CFBundleIdentifier": launch["bundleId"],
            "CFBundleInfoDictionaryVersion": "6.0",
            "CFBundleName": name,
            "CFBundlePackageType": "APPL",
            "CFBundleShortVersionString": version,
            "CFBundleSignature": "????",
            "LSApplicationCategoryType": launch["appCategory"],
            "CFBundleVersion": version,
            "NSHumanReadableCopyright": launch["copyright"],
            "NSHighResolutionCapable": True,
        }, handle)
    (contents / "PkgInfo").write_bytes(b"APPL????")
    shutil.copyfile(args.icon, contents / "Resources" / f"{name}.icns")
    if args.safari_extension is not None:
        if not args.safari_extension.is_dir() or args.safari_extension.suffix != ".appex":
            fail(f"invalid Safari extension bundle: {args.safari_extension}")
        plugins_dir = contents / "PlugIns"
        plugins_dir.mkdir(parents=True, exist_ok=True)
        shutil.copytree(args.safari_extension, plugins_dir / args.safari_extension.name)
    print(f"assembled {app} for {target} with modules {','.join(modules)}")


if __name__ == "__main__":
    main()
