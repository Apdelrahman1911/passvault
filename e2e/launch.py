"""Launch mobile bundles. Desktop launch is owned by the session's app.launch command."""
import os
import subprocess


def launch_session_app(ui):
    if os.environ["PV_ROW"] not in ("ios", "android"):
        ui.cmd("app.launch", id=os.environ["PV_APP"])


def main():
    app = os.environ["PV_APP"]
    if os.environ["PV_ROW"] == "android":
        subprocess.run(["adb", "shell", "am", "start", "-W", "-n",
                        f"{app}/com.passvault.android.MainActivity"], check=True)
    elif os.environ["PV_ROW"] == "ios":
        subprocess.run(["xcrun", "simctl", "launch", os.environ["AXE_DEVICE"], app], check=True)


if __name__ == "__main__":
    main()
