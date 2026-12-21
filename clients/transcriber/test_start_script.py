"""start_transcription_client.sh with a fake docker (and fake gpu tools) on the PATH and a fake boat."""
import base64
import os
import shutil
import subprocess
import tempfile
import threading
import unittest
from http.server import BaseHTTPRequestHandler, HTTPServer

SCRIPT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "start_transcription_client.sh")


class FakeBoat(BaseHTTPRequestHandler):
    status = 409
    authorizations = []
    paths = []

    def log_message(self, *args):
        pass

    def do_POST(self):
        FakeBoat.authorizations.append(self.headers.get("Authorization"))
        FakeBoat.paths.append(self.path)
        self.send_response(FakeBoat.status)
        self.send_header("Content-Length", "0")
        self.end_headers()


@unittest.skipUnless(shutil.which("bash") and shutil.which("curl"), "needs bash and curl")
class StartScriptTest(unittest.TestCase):

    def setUp(self):
        self.bin = tempfile.mkdtemp()
        self.log = os.path.join(self.bin, "docker.log")
        FakeBoat.status = 409
        FakeBoat.authorizations = []
        FakeBoat.paths = []
        self.server = HTTPServer(("127.0.0.1", 0), FakeBoat)
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        # docker records its arguments and the password it would see; nvidia runtime only when asked for
        self.tool("docker", f"""
echo "$*" >> '{self.log}'
case "$1" in
  info) if [ "$2" = --format ]; then echo "${{FAKE_RUNTIMES:-{{}}}}"; fi ;;
  container) [ -n "$FAKE_RUNNING" ] || exit 1 ;;
  run) echo "env BOAT_PASSWORD=$BOAT_PASSWORD" >> '{self.log}'; echo c0ffee ;;
esac
exit 0""")
        # the real one would keep this machine awake: records what it would hold and for what, then holds a bit
        self.inhibit_log = os.path.join(self.bin, "inhibit.log")
        self.tool("systemd-inhibit", f"echo \"$*\" >> '{self.inhibit_log}'; sleep 3")
        self.tool("hostname", "echo 'my pc'")

    def tearDown(self):
        self.server.shutdown()
        self.server.server_close()
        shutil.rmtree(self.bin)

    def tool(self, name, body):
        path = os.path.join(self.bin, name)
        with open(path, "w") as f:
            f.write("#!/bin/sh\n" + body + "\n")
        os.chmod(path, 0o755)

    def run_script(self, *args, password="p\"w\\ord", **env):
        environment = {
            "PATH": self.bin + ":/usr/bin:/bin",
            "BOAT_URL": f"http://127.0.0.1:{self.server.server_port}/boat/",
            "BOAT_USER": "whisper",
            "BOAT_PASSWORD": password,
            **env,
        }
        return subprocess.run(["bash", SCRIPT, *args], env=environment, capture_output=True, text=True, stdin=subprocess.DEVNULL)

    def inhibited(self):
        if not os.path.exists(self.inhibit_log):
            return ""
        with open(self.inhibit_log) as f:
            return f.read()

    def docker_calls(self):
        with open(self.log) as f:
            return f.read()

    def test_starts_the_cpu_image_with_a_small_model(self):
        result = self.run_script()

        self.assertEqual(result.returncode, 0, result.stderr)
        calls = self.docker_calls()
        self.assertIn("pull -q ghcr.io/rarspace01/boat-transcriber:latest", calls)
        self.assertIn("-e WHISPER_MODEL=small", calls)
        self.assertNotIn("--gpus", calls)
        # boat's address without /boat, the password only from the environment, never as an argument
        self.assertIn("env BOAT_PASSWORD=p\"w\\ord", calls)
        self.assertNotIn("p\"w\\ord", calls.replace("env BOAT_PASSWORD=p\"w\\ord", ""))
        self.assertIn("-e BOAT_PASSWORD -e CLIENT_NAME", calls)

    def test_checks_the_login_without_taking_a_video(self):
        self.run_script()

        self.assertEqual(FakeBoat.authorizations, ["Basic " + base64.b64encode(b"whisper:p\"w\\ord").decode()])
        self.assertEqual(FakeBoat.paths, ["/boat/api/transcription/none/heartbeat?client=my-pc"])

    def test_stops_on_a_wrong_login(self):
        FakeBoat.status = 401
        result = self.run_script()

        self.assertNotEqual(result.returncode, 0)
        self.assertIn("doesn't take this user and password", result.stderr)
        self.assertNotIn(" run ", self.docker_calls())

    def test_stops_for_a_user_which_is_no_transcription_client(self):
        FakeBoat.status = 403
        result = self.run_script()

        self.assertIn("isn't a transcription client", result.stderr)

    def test_takes_the_nvidia_image_with_the_container_toolkit(self):
        self.tool("nvidia-smi", "echo 'GPU 0: Some Card'")
        result = self.run_script(FAKE_RUNTIMES='{"nvidia":{},"runc":{}}')

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("found: nvidia", result.stdout)
        calls = self.docker_calls()
        self.assertIn("--gpus all", calls)
        self.assertIn("boat-transcriber:gpu", calls)
        self.assertIn("WHISPER_MODEL=large-v3-turbo", calls)

    def test_uses_the_cpu_when_docker_cant_reach_the_nvidia_gpu(self):
        self.tool("nvidia-smi", "echo 'GPU 0: Some Card'")
        result = self.run_script()

        self.assertIn("found: cpu", result.stdout)
        self.assertIn("NVIDIA Container Toolkit", result.stderr)

    def test_replaces_a_running_client_and_takes_the_options(self):
        result = self.run_script("--model", "medium", "--name", "whisper2", FAKE_RUNNING="1")

        self.assertEqual(result.returncode, 0, result.stderr)
        calls = self.docker_calls()
        self.assertIn("rm -f whisper2", calls)
        self.assertIn("--name whisper2", calls)
        self.assertIn("WHISPER_MODEL=medium", calls)

    def test_keeps_the_machine_awake_while_the_container_runs(self):
        result = self.run_script()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("stays awake while the client runs", result.stdout)
        inhibited = self.inhibited()
        self.assertIn("--what=sleep:idle:handle-lid-switch --mode=block", inhibited)
        # held by a loop waiting for the container started, by its id
        self.assertIn("docker wait", inhibited)
        self.assertTrue(inhibited.strip().endswith("c0ffee"), inhibited)

    def test_lets_the_machine_sleep_when_asked(self):
        for args, env in [(("--allow-sleep",), {}), ((), {"BOAT_ALLOW_SLEEP": "1"})]:
            result = self.run_script(*args, **env)

            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(self.inhibited(), "")
            self.assertNotIn("stays awake", result.stdout)

    def test_says_the_languages_are_boats(self):
        result = self.run_script("--language", "de")

        self.assertNotEqual(result.returncode, 0)
        self.assertIn("SUBTITLE_LANGUAGES", result.stderr)

    def test_only_prints_on_a_dry_run(self):
        result = self.run_script("--dry-run", "--amd")

        # no /dev/kfd here: the amd image needs the driver
        if os.path.exists("/dev/kfd"):
            self.assertIn("boat-transcriber:rocm", result.stdout)
        else:
            self.assertIn("no /dev/kfd", result.stderr)
        self.assertEqual(FakeBoat.authorizations, [])

    def test_asks_for_https(self):
        result = self.run_script(BOAT_URL="boat.example.org")

        self.assertIn("starts with https://", result.stderr)


if __name__ == "__main__":
    unittest.main()
