"""Runs the boat transcriber on a gpu of modal.com.

    python modal_transcriber.py                # one client
    python modal_transcriber.py --clients 3    # scales up or down to 3 clients
    python modal_transcriber.py --clients 0    # stops all clients

The script deploys the app and returns: the clients are detached from the terminal. A client ends once boat had no
video 3 times in a row, or couldn't be reached for 5 minutes, so that no gpu is paid for an empty queue
(IDLE_EXIT_ATTEMPTS and UNREACHABLE_EXIT_SECONDS in the secret change that, IDLE_EXIT_ATTEMPTS=0 keeps it running).
Before a client is started, boat is asked whether a video waits, without a gpu: none is started for an empty queue. `start_daily` starts the ended ones again once a day, at 03:00 UTC; run the script to start them at once.
A client ends after 24 h at the latest. Running clients keep the code they were
started with: scale to 0 and up again after a change. `modal app stop boat-transcriber` removes the app.

The secret `custom-secret` (https://modal.com/secrets) has to hold BOAT_URL, BOAT_USER and BOAT_PASSWORD of a
transcription client; WHISPER_MODEL, CLIENT_NAME and the other settings of the README work there too.
The models are kept in the volume `boat-whisper-models`.
"""
import argparse

import modal

APP = "boat-transcriber"
MAX_CLIENTS = 10
IDLE_EXIT_ATTEMPTS = 3
UNREACHABLE_EXIT_SECONDS = 5 * 60
PYTHON = "3.12"
SITE = f"/usr/local/lib/python{PYTHON}/site-packages"

app = modal.App(APP)
secret = modal.Secret.from_name("custom-secret")
models = modal.Volume.from_name("boat-whisper-models", create_if_missing=True)
# the number of clients wanted and the call of each running one
state = modal.Dict.from_name(APP, create_if_missing=True)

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
              timeout=24 * 60 * 60, max_containers=MAX_CLIENTS)
def transcribe(index: int = 0):
    """One client: runs until it had nothing to do for a while, is cancelled or times out; the video it has then goes to
    another client after 10 minutes."""
    import os
    import sys

    # tells the clients apart on the admin page, unless the secret names it
    os.environ.setdefault("CLIENT_NAME", f"modal-{index}")
    os.environ.setdefault("IDLE_EXIT_ATTEMPTS", str(IDLE_EXIT_ATTEMPTS))
    os.environ.setdefault("UNREACHABLE_EXIT_SECONDS", str(UNREACHABLE_EXIT_SECONDS))
    sys.path.insert(0, "/app")
    import transcriber

    transcriber.main()
    models.commit()


def is_running(call) -> bool:
    """False once the call ended. Raises if Modal can't tell: a client taken for ended would be started a second time."""
    try:
        call.get(timeout=0)
    except (modal.exception.ConnectionError, modal.exception.ServiceError, modal.exception.InternalError,
            modal.exception.ResourceExhaustedError, modal.exception.AuthError, modal.exception.PermissionDeniedError):
        raise
    except Exception as error:
        # "no result yet" is the TimeoutError of Python without a message, not the one of modal.exception. Modal's own
        # say that the call timed out or expired, and one with a message is an error the client ended with.
        return type(error) in (TimeoutError, modal.exception.TimeoutError) and not error.args
    return False


def has_work() -> bool:
    """Whether a video waits in boat, False as well if boat can't be reached. Asked without a gpu."""
    import os
    import sys

    sys.path.insert(0, "/app")
    import transcriber

    boat = transcriber.Boat(os.environ["BOAT_URL"], os.environ["BOAT_USER"], os.environ["BOAT_PASSWORD"], "modal-scale")
    try:
        # short of the 5 minutes Modal gives this function
        waiting = transcriber.with_retries(boat.waiting, seconds=120)
    except transcriber.BoatUnavailable as error:
        print(f"boat can't be asked: {error}")
        return False
    print(f"{waiting} video(s) waiting")
    return waiting > 0


# one container, so that two runs don't start the same client twice
@app.function(image=image, secrets=[secret], max_containers=1)
def scale(clients: int | None = None) -> list[int]:
    """Starts or cancels clients until `clients` run, None keeps the number of the last time."""
    if clients is None:
        clients = state.get("clients", 0)
    state["clients"] = clients
    calls = {index: call_id for index, call_id in state.get("calls", {}).items()
             if is_running(modal.FunctionCall.from_id(call_id))}
    for index in [index for index in calls if index >= clients]:
        # without terminating the container the threads of the client would go on
        modal.FunctionCall.from_id(calls[index]).cancel(terminate_containers=True)
        del calls[index]
        state["calls"] = calls
    missing = [index for index in range(clients) if index not in calls]
    if missing and has_work():
        for index in missing:
            calls[index] = transcribe.spawn(index).object_id
            # kept at once: a client whose call isn't known can't be stopped anymore
            state["calls"] = calls
    state["calls"] = calls
    return sorted(calls)


@app.function(image=image, schedule=modal.Cron("0 3 * * *"))
def start_daily():
    """Starts the clients that ended again."""
    scale.remote()


def main():
    parser = argparse.ArgumentParser(description="Runs the boat transcriber on modal.com, detached.")
    parser.add_argument("--clients", type=int, default=1, choices=range(MAX_CLIENTS + 1),
                        help="number of clients to scale to, 0 stops all (default: %(default)s)")
    clients = parser.parse_args().clients
    with modal.enable_output():
        app.deploy()
        running = modal.Function.from_name(APP, "scale").remote(clients)
    print(f"{len(running)} client(s) running")
    if len(running) < clients:
        print("the others start once a video waits in boat: run again or wait for the daily run")


if __name__ == "__main__":
    main()
