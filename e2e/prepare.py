import hashlib
import json
import os
import platform
import re
import secrets
import subprocess
import tempfile
import time
from pathlib import Path

# The iOS row runs the arm64 Simulator app in x86sim on an x86_64 Linux runner.
HOSTS = {"android": ("Linux", "x86_64"), "linux": ("Linux", "x86_64"),
         "ios": ("Linux", "x86_64"), "windows": ("Windows", "amd64")}


RESOLUTION_REFUSED = re.compile(
    r"was not found in any of the following sources|Could not resolve all|Could not GET|"
    r"Received status code (403|429|5[0-9][0-9])"
)
REPOSITORY_PROBES = (
    "https://repo.maven.apache.org/maven2/org/jetbrains/kotlin/multiplatform/"
    "org.jetbrains.kotlin.multiplatform.gradle.plugin/maven-metadata.xml",
    "https://plugins.gradle.org/m2/org/gradle/toolchains/foojay-resolver-convention/"
    "org.gradle.toolchains.foojay-resolver-convention.gradle.plugin/maven-metadata.xml",
)


def probe_repositories():
    """Log only the HTTP status of the reviewed public repositories (no response bodies)."""
    import urllib.error
    import urllib.request
    for url in REPOSITORY_PROBES:
        host = url.split("/")[2]
        try:
            with urllib.request.urlopen(urllib.request.Request(url, method="HEAD"), timeout=20) as reply:
                status = reply.status
        except urllib.error.HTTPError as error:
            status = error.code
        except OSError as error:
            status = type(error).__name__
        print(f"repository probe: {status} {host}", flush=True)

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
    return {"smoke": "debug", "full": "storeScreenshot", "gallery": "storeScreenshot"}[mode]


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
        # A cold CI Gradle home is sometimes refused by the plugin/dependency repositories for
        # minutes; such refusals log the repositories' HTTP status and back off longer.
        for attempt in range(3):
            process = subprocess.Popen((gradle, *args), stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                       text=True, errors="replace")
            refused = False
            for line in process.stdout:
                print(line, end="", flush=True)
                refused = refused or bool(RESOLUTION_REFUSED.search(line))
            if process.wait() == 0:
                return
            if attempt == 2:
                raise subprocess.CalledProcessError(process.returncode, (gradle, *args))
            if refused:
                print(f"::warning::Gradle repository resolution was refused (attempt {attempt + 1} of 3)", flush=True)
                probe_repositories()
            time.sleep((60 if refused else 10) * (attempt + 1))

    def wait_for_android_emulator():
        if os.environ.get("PV_ANDROID_WAIT_BOOT") != "1":
            return
        device = os.environ.get("PV_DEVICE", "emulator-5554")
        pid_text = os.environ.get("PV_ANDROID_EMULATOR_PID", "").strip()
        emu_pid = int(pid_text) if pid_text.isdigit() else None
        deadline = time.monotonic() + 360
        while time.monotonic() < deadline:
            res = subprocess.run(
                ["adb", "-s", device, "shell", "getprop", "sys.boot_completed"],
                capture_output=True, text=True, check=False,
            )
            if res.returncode == 0 and res.stdout.strip() == "1":
                run("adb", "-s", device, "shell", "input", "keyevent", "KEYCODE_WAKEUP")
                run("adb", "-s", device, "shell", "wm", "dismiss-keyguard")
                return
            if emu_pid is not None:
                try:
                    os.kill(emu_pid, 0)
                except ProcessLookupError:
                    log = Path(os.environ.get("RUNNER_TEMP", "/tmp")) / "emulator.log"
                    if log.is_file():
                        print(log.read_text(errors="replace")[-4000:], flush=True)
                    raise RuntimeError("Android emulator exited before finishing boot")
            time.sleep(2)
        log = Path(os.environ.get("RUNNER_TEMP", "/tmp")) / "emulator.log"
        if log.is_file():
            print(log.read_text(errors="replace")[-4000:], flush=True)
        raise RuntimeError("Timed out waiting for Android emulator boot")

    gradle = str(Path("gradlew.bat" if row == "windows" else "gradlew").resolve())
    if row == "android":
        app = "com.passvault.android.debug"
        # Full runs use the existing screenshot-only APK on the disposable emulator.
        variant = android_variant(os.environ["PV_MODE"])
        run_gradle(f":app-android:assemble{variant[0].upper()}{variant[1:]}")
        wait_for_android_emulator()
        apk, = Path("app-android/build/outputs/apk", variant).glob("*.apk")
        run("adb", "install", "-r", str(apk))
        run("adb", "shell", "pm", "clear", app)
    elif row == "ios":
        from e2e import x86sim
        app = "com.passvault.ios.debug"
        # Built by xtool earlier in the job (scripts/apple-linux/build-ios-app.sh simulator).
        bundle = Path(os.environ["PV_IOS_APP"])
        if not (bundle / "Info.plist").is_file():
            raise RuntimeError("Simulator app bundle missing")
        x86sim.install(bundle)
    else:
        app = "passvault"
        run_gradle(":app-desktop:createReleaseDistributable")
        package = Path("app-desktop/build/compose/binaries/main-release/app").resolve()
        launcher = package / {"Linux": "PassVault/bin/PassVault",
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
