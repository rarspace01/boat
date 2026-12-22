"""Runs the boat transcriber on a gpu of modal.com.

    modal run modal_transcriber.py            # one client, until it ends or the timeout (24 h) is reached
    modal run modal_transcriber.py --clients 3
    modal deploy modal_transcriber.py         # + a client started every day, see `keep_running`

The secret `custom-secret` (https://modal.com/secrets) has to hold BOAT_URL, BOAT_USER and BOAT_PASSWORD of a
transcription client; WHISPER_MODEL, CLIENT_NAME and the other settings of the README work there too.
The models are kept in the volume `boat-whisper-models`.
"""
import modal

PYTHON = "3.12"
SITE = f"/usr/local/lib/python{PYTHON}/site-packages"

app = modal.App("boat-transcriber")
secret = modal.Secret.from_name("custom-secret")
models = modal.Volume.from_name("boat-whisper-models", create_if_missing=True)

image = (
    modal.Image.debian_slim(python_version=PYTHON)
    .pip_install_from_requirements("requirements.txt")
    .pip_install_from_requirements("requirements-gpu.txt")
    .env({
        # where pip puts the CUDA libraries
        "LD_LIBRARY_PATH": f"{SITE}/nvidia/cublas/lib:{SITE}/nvidia/cudnn/lib",
        "HF_HOME": "/models",
        "PYTHONUNBUFFERED": "1",
        "WHISPER_DEVICE": "cuda",
    })
    .add_local_file("transcriber.py", "/app/transcriber.py")
)


@app.function(image=image, secrets=[secret], gpu="T4", volumes={"/models": models},
              timeout=24 * 60 * 60, max_containers=10)
def transcribe(index: int = 0):
    """One client: runs until modal stops it, its video then goes to another client after 10 minutes."""
    import os
    import sys

    # tells the clients apart on the admin page, unless the secret names it
    os.environ.setdefault("CLIENT_NAME", f"modal-{index}")
    sys.path.insert(0, "/app")
    import transcriber

    transcriber.main()
    models.commit()


@app.function(image=image, schedule=modal.Period(days=1))
def keep_running():
    """Only with `modal deploy`: a client a day, as one ends after 24 h."""
    transcribe.spawn(0)


@app.local_entrypoint()
def main(clients: int = 1):
    calls = [transcribe.spawn(index) for index in range(clients)]
    for call in calls:
        call.get()
