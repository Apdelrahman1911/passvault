import json
import os
import subprocess
import sys
import time
from pathlib import Path


def drive():
    # Import the exact same upstream revision as the server.
    sys.path.insert(0, str(Path(".ui-driver").resolve()))
    from agent import Client
    from e2e.check_result import Evidence, report
    from e2e.scenarios import exercise

    work = Path(os.environ["PV_WORK"])
    ignored = set(json.loads(os.environ["PV_OLD_SESSIONS"]))
    evidence = Evidence(os.environ["PV_MODE"])
    screenshots = work / "screenshots"
    screenshots.mkdir(exist_ok=True)
    client = None
    status = 1
    diag = []
    try:
        deadline = time.monotonic() + 480
        while time.monotonic() < deadline:
            for path in Path(os.environ["RUNNER_TEMP"]).glob("ui-session-*/connection.json"):
                if str(path.parent) in ignored:
                    continue
                try:
                    connection = json.loads(path.read_bytes())
                except (OSError, ValueError):
                    continue
                if connection["transport"] == "local":
                    client = Client(connection, work / "token")
                    client.identify()
                    break
            if client:
                break
            time.sleep(1)
        if client is None:
            raise TimeoutError("Timed out waiting for local ui-test-actions connection")
        if os.environ["PV_ROW"] == "ios":
            # Require the Linux x86sim backend rather than any other iOS driver.
            reply = client.command("device.info", {})
            driver = ((reply.get("result") or {}).get("driver") or {}).get("name") if reply.get("ok") else None
            if driver != "ios_x86sim":
                raise RuntimeError("The session did not select the x86sim iOS backend")
        if os.environ["PV_MODE"] == "gallery":
            from e2e.gallery import exercise_gallery
            exercise_gallery(client, evidence, screenshots, diag=diag)
        else:
            exercise(client, evidence, screenshots, diag=diag)
        status = 0
    except Exception as exc:
        if evidence.active is not None:
            evidence.finish("fail")
        code = getattr(exc, "code", None)
        diag.append(f"error={type(exc).__name__}" + (f":{code}" if code else ""))
        raise
    finally:
        try:
            if client:
                client.close_session()
        except Exception as exc:
            diag.append(f"close_error={type(exc).__name__}")
            status = 1
            raise
        finally:
            (work / "diagnostic.txt").write_text("\n".join(diag[-60:]) + "\n", encoding="utf-8")
            (work / "result.xml").write_bytes(report(evidence.results))
            manifest = evidence.manifest(os.environ["GITHUB_SHA"], os.environ["PV_ROW"])
            (work / "evidence.json").write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
            pending = work / "exit.tmp"
            pending.write_text(str(status))
            pending.replace(work / "exit")


if __name__ == "__main__":
    if "--drive" in sys.argv:
        drive()
    else:
        flags = ({"creationflags": subprocess.CREATE_NEW_PROCESS_GROUP | subprocess.DETACHED_PROCESS}
                 if os.name == "nt" else {"start_new_session": True})
        env = os.environ.copy()
        env["PV_OLD_SESSIONS"] = json.dumps([str(p) for p in Path(env["RUNNER_TEMP"]).glob("ui-session-*")])
        subprocess.Popen([sys.executable, "-m", "e2e.start_client", "--drive"],
                         stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                         stderr=subprocess.DEVNULL, env=env, **flags)
