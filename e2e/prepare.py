import hashlib
import json
import os
import platform
import secrets
import subprocess
import tempfile
import time
from pathlib import Path

HOSTS = {"android": ("Linux", "x86_64"), "linux": ("Linux", "x86_64"),
         "ios": ("Darwin", "arm64"), "macos-arm64": ("Darwin", "arm64"),
         "macos-intel": ("Darwin", "x86_64"), "windows": ("Windows", "amd64")}


def verify_host(row, system, machine):
    expected_system, arch = HOSTS[row]
    if (system, machine.lower()) != (expected_system, arch):
        raise RuntimeError("Unexpected runner OS or architecture")


def token(path):
    value = secrets.token_hex(32)
    with os.fdopen(os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "w") as out:
        out.write(value)
    print(f"::add-mask::{value}", flush=True)
    return hashlib.sha256(value.encode()).hexdigest()


def export(file, key, value):
    with open(os.environ[file], "a", encoding="utf-8") as out:
        print(f"{key}={value}", file=out)


def android_variant(mode):
    return {"smoke": "debug", "full": "storeScreenshot"}[mode]


def main():
    row = os.environ["PV_ROW"]
    verify_host(row, platform.system(), platform.machine())
    work = Path(tempfile.mkdtemp(dir=os.environ["RUNNER_TEMP"], prefix="pv-e2e-"))
    profile = work / "profile"
    profile.mkdir(mode=0o700)
    export("GITHUB_ENV", "PV_WORK", work)
    export("GITHUB_OUTPUT", "digest", token(work / "token"))
    def run(*args):
        subprocess.run(args, check=True)

    def run_gradle(*args):
        for attempt in range(3):
            try:
                subprocess.run((gradle, *args), check=True)
                return
            except subprocess.CalledProcessError:
                if attempt < 2:
                    time.sleep(10 * (attempt + 1))
                    continue
                raise

    gradle = str(Path("gradlew.bat" if row == "windows" else "gradlew").resolve())
    if row == "android":
        app = "com.passvault.android.debug"
        # Full runs use the existing screenshot-only APK on the disposable emulator.
        variant = android_variant(os.environ["PV_MODE"])
        run_gradle(f":app-android:assemble{variant[0].upper()}{variant[1:]}")
        apk, = Path("app-android/build/outputs/apk", variant).glob("*.apk")
        run("adb", "install", "-r", str(apk))
        run("adb", "shell", "pm", "clear", app)
    elif row == "ios":
        app = "com.passvault.ios.debug"
        device = os.environ["AXE_DEVICE"]
        build = work / "ios"
        run("xcodebuild", "-project", "iosApp/iosApp.xcodeproj", "-scheme", "PassVault",
            "-configuration", "Debug", "-destination", f"id={device}", "-derivedDataPath",
            build, "CODE_SIGNING_ALLOWED=NO", "build")
        bundle, = (build / "Build/Products/Debug-iphonesimulator").glob("*.app")
        run("xcrun", "simctl", "install", device, bundle)
    else:
        app = "passvault"
        run_gradle(":app-desktop:createReleaseDistributable")
        package = Path("app-desktop/build/compose/binaries/main-release/app").resolve()
        launcher = package / {"Linux": "PassVault/bin/PassVault", "Darwin":
                              "PassVault.app/Contents/MacOS/PassVault",
                              "Windows": "PassVault/PassVault.exe"}[platform.system()]
        if not launcher.is_file():
            raise RuntimeError("Packaged launcher missing")
        export("GITHUB_ENV", "PV_LAUNCHER", launcher)
        options = f'-Duser.home="{profile}"'
        if row == "windows":
            options += " -Djavax.accessibility.assistive_technologies=com.sun.java.accessibility.AccessBridge"
        if row == "linux":
            jar = Path("/usr/share/java/java-atk-wrapper.jar")
            native, = Path("/usr/lib").rglob("libatk-wrapper.so")
            runtime_lib = launcher.parent.parent / "lib/runtime/lib"
            if not jar.is_file() or not runtime_lib.is_dir():
                raise RuntimeError("Java ATK wrapper or bundled runtime lib missing")
            options += f" -Xbootclasspath/a:{jar} -Dsun.boot.library.path={runtime_lib}:{native.parent}"
            options += " -Djavax.accessibility.assistive_technologies=org.GNOME.Accessibility.AtkWrapper"
            export("GITHUB_ENV", "UI_TEST_LINUX_ATSPI_ACTION_CLICK", "1")
        export("GITHUB_ENV", "JAVA_TOOL_OPTIONS", options)
        export("GITHUB_OUTPUT", "desktop", json.dumps({app: {"argv": [str(launcher)]}}))
    export("GITHUB_ENV", "PV_APP", app)


if __name__ == "__main__":
    main()
