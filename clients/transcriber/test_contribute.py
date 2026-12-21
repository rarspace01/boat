"""contribute.sh with a fake uv (which installs a fake python) and a fake boat; the real thing runs in the workflow."""
import os
import shutil
import stat
import subprocess
import tempfile
import threading
import unittest
from http.server import BaseHTTPRequestHandler, HTTPServer

FOLDER = os.path.dirname(os.path.abspath(__file__))
SCRIPT = os.path.join(FOLDER, "contribute.sh")

# the python of the venv: notes the settings it gets, fails the test for those in FAKE_BROKEN, "transcribes" until killed
FAKE_PYTHON = r"""#!/bin/sh
echo "$1 $WHISPER_DEVICE:$WHISPER_COMPUTE $WHISPER_MODEL $BOAT_URL $BOAT_PASSWORD" >> "$FAKE_LOG"
if [ "$1" = - ]; then
  case " $FAKE_BROKEN " in *" $WHISPER_DEVICE:$WHISPER_COMPUTE "*) echo "no such luck"; exit 1 ;; esac
  exit 0
fi
while :; do sleep 1; done
"""


class FakeBoat(BaseHTTPRequestHandler):
    status = 409

    def log_message(self, *args):
        pass

    def do_POST(self):
        self.send_response(FakeBoat.status)
        self.send_header("Content-Length", "0")
        self.end_headers()


@unittest.skipUnless(shutil.which("bash") and shutil.which("curl"), "needs bash and curl")
class ContributeTest(unittest.TestCase):

    def setUp(self):
        FakeBoat.status = 409
        self.folder = tempfile.mkdtemp()
        self.home = os.path.join(self.folder, "client")
        self.log = os.path.join(self.folder, "python.log")
        self.bin = os.path.join(self.folder, "bin")
        os.mkdir(self.bin)
        python = os.path.join(self.folder, "fake_python")
        self.write(python, FAKE_PYTHON)
        self.tool("uv", f"""
if [ "$1" = venv ]; then for last; do :; done; mkdir -p "$last/bin"; cp '{python}' "$last/bin/python"; fi
echo "uv $*" >> '{self.log}'""")
        self.tool("uname", 'case "$1" in -s) echo Linux ;; *) echo x86_64 ;; esac')
        self.tool("getconf", "echo glibc 2.39")
        self.tool("hostname", "echo 'my pc'")
        self.server = HTTPServer(("127.0.0.1", 0), FakeBoat)
        threading.Thread(target=self.server.serve_forever, daemon=True).start()

    def tearDown(self):
        self.run_script("stop")
        self.server.shutdown()
        self.server.server_close()
        shutil.rmtree(self.folder)

    def write(self, path, text):
        with open(path, "w") as f:
            f.write(text)
        os.chmod(path, 0o755)

    def tool(self, name, body):
        self.write(os.path.join(self.bin, name), "#!/bin/sh\n" + body + "\n")

    def run_script(self, *args, login=True, **env):
        environment = {"PATH": self.bin + ":/usr/bin:/bin", "HOME": self.folder, "BOAT_HOME": self.home,
                       "BOAT_SOURCE": "file://" + FOLDER, "BOAT_ALLOW_SLEEP": "1", "FAKE_LOG": self.log}
        if login:
            environment.update(BOAT_URL=f"http://127.0.0.1:{self.server.server_port}/boat/", BOAT_USER="whisper",
                               BOAT_PASSWORD="p\"w $x'")
        environment.update(env)
        # piped into bash as in the one-liner; a session of its own has no terminal to ask on
        with open(SCRIPT) as script:
            return subprocess.run(["bash", "-s", "--", *args], env=environment, capture_output=True, text=True,
                                  stdin=script, start_new_session=True)

    def logged(self):
        if not os.path.exists(self.log):
            return ""
        with open(self.log) as f:
            return f.read()

    def test_installs_starts_remembers_the_login_and_uninstalls(self):
        result = self.run_script()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("Thank you! my-pc transcribes for boat", result.stdout)
        address = f"http://127.0.0.1:{self.server.server_port}"
        client = f"{self.home}/transcriber.py cpu:int8 small {address} p\"w $x'"
        self.assertIn(client, self.logged())
        self.assertNotIn("requirements-gpu.txt", self.logged())
        self.assertNotIn("requirements-mlx.txt", self.logged())
        self.assertEqual(stat.S_IMODE(os.stat(os.path.join(self.home, "config")).st_mode), 0o600)
        self.assertNotIn("p\"w", result.stdout + result.stderr)
        self.assertIn("running (pid", self.run_script("status").stdout)

        # again, without the login: from the config, and the running client is replaced
        again = self.run_script(login=False)
        self.assertEqual(again.returncode, 0, again.stderr)
        self.assertIn("stopped the running client", again.stdout)
        self.assertEqual(self.logged().count(client), 2)

        self.assertIn("removed", self.run_script("uninstall").stdout)
        self.assertFalse(os.path.exists(self.home))

    def test_takes_the_first_setting_which_works_on_the_gpu(self):
        self.tool("nvidia-smi", "echo 'GPU 0: Some Card'")
        result = self.run_script(FAKE_BROKEN="cuda:float16")

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("requirements-gpu.txt", self.logged())
        self.assertIn("doesn't work here: no such luck", result.stdout)
        self.assertIn("transcriber.py cuda:int8_float16 large-v3-turbo", self.logged())

    def test_takes_the_cpu_when_the_gpu_doesnt_work(self):
        self.tool("nvidia-smi", "echo 'GPU 0: Some Card'")
        self.run_script(FAKE_BROKEN="cuda:float16 cuda:int8_float16 cuda:int8_float32")

        self.assertIn("transcriber.py cpu:int8 small", self.logged())

    def test_takes_the_gpu_of_an_apple_chip(self):
        self.tool("uname", 'case "$1" in -s) echo Darwin ;; *) echo arm64 ;; esac')
        result = self.run_script()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("requirements-mlx.txt", self.logged())
        self.assertIn("transcriber.py mlx: large-v3-turbo", self.logged())

    def test_takes_the_cpu_of_an_apple_chip_when_mlx_doesnt_work(self):
        self.tool("uname", 'case "$1" in -s) echo Darwin ;; *) echo arm64 ;; esac')
        self.run_script(FAKE_BROKEN="mlx:")

        self.assertIn("transcriber.py cpu:int8 small", self.logged())

    def test_takes_no_video_when_whisper_doesnt_run(self):
        result = self.run_script(FAKE_BROKEN="cpu:int8")

        self.assertNotEqual(result.returncode, 0)
        self.assertIn("whisper doesn't run on this computer", result.stderr)
        self.assertNotIn("transcriber.py cpu", self.logged())

    def test_installs_nothing_on_a_wrong_login(self):
        for status, message in [(401, "doesn't take this user"), (403, "isn't a transcription client")]:
            FakeBoat.status = status
            result = self.run_script()

            self.assertNotEqual(result.returncode, 0)
            self.assertIn(message, result.stderr)
            self.assertEqual(self.logged(), "")
            self.assertFalse(os.path.exists(os.path.join(self.home, "config")))

    def test_says_what_is_missing_without_a_terminal(self):
        self.assertIn("BOAT_URL is not set", self.run_script(login=False).stderr)

    def test_uninstall_leaves_other_folders_and_files_alone(self):
        os.mkdir(self.home)
        other = os.path.join(self.home, "thesis.txt")
        self.write(other, "mine")
        self.assertIn("isn't an installation", self.run_script("uninstall").stderr)
        self.assertTrue(os.path.exists(other))

        self.run_script()
        self.assertIn("other files, they are kept", self.run_script("uninstall").stdout)
        self.assertEqual(os.listdir(self.home), ["thesis.txt"])


if __name__ == "__main__":
    unittest.main()
