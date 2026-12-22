#!/usr/bin/env bash
# Lets this computer (Linux or macOS) transcribe videos for boat. Needs neither Docker nor root nor Python:
#
#   BOAT_URL=https://boat.example.org BOAT_USER=whisper BOAT_PASSWORD=... \
#     bash -c "$(curl -fsSL https://raw.githubusercontent.com/rarspace01/boat/main/clients/transcriber/contribute.sh)"
#
# It installs everything into ~/.boat-transcriber, tries the gpu (NVIDIA or Apple) and starts the client in the background. It
# asks for what is left out in front. Run again, it updates and restarts the client without asking.
#
# Commands (~/.boat-transcriber/contribute.sh COMMAND):
#   start       install or update, and start (default)
#   status      whether it runs, and the last lines of its log
#   logs        follow the log
#   stop        stop it, the video it works on goes to another client
#   uninstall   stop it and delete everything it installed
#
# The settings of transcriber.py work too, e.g. WHISPER_MODEL=medium; BOAT_ALLOW_SLEEP=1 lets the computer sleep.
set -euo pipefail

HOME_DIR="${BOAT_HOME:-${HOME:?}/.boat-transcriber}"
SOURCE="${BOAT_SOURCE:-https://raw.githubusercontent.com/rarspace01/boat/main/clients/transcriber}"
CONFIG="$HOME_DIR/config"
LOG="$HOME_DIR/transcriber.log"
PID_FILE="$HOME_DIR/pid"
PYTHON="$HOME_DIR/venv/bin/python"

die() { echo "error: $*" >&2; exit 1; }

# --- the running client ---------------------------------------------------------------------------------------------
# its pid, if it is still ours: after a reboot another process may have the number
running_pid() {
    local pid
    [ -f "$PID_FILE" ] || return 1
    pid=$(cat "$PID_FILE")
    [ -n "$pid" ] || return 1
    case "$(ps -p "$pid" -o command= 2>/dev/null || true)" in *transcriber.py*) echo "$pid" ;; *) return 1 ;; esac
}

stop_client() {
    local pid
    pid=$(running_pid) || return 1
    # asked to stop it would finish its video first, which takes up to hours on a cpu
    kill "$pid" 2>/dev/null || true
    for _ in 1 2 3 4 5; do kill -0 "$pid" 2>/dev/null || return 0; sleep 1; done
    kill -9 "$pid" 2>/dev/null || true
}

# --- boat -----------------------------------------------------------------------------------------------------------
has_terminal() { (: </dev/tty) 2>/dev/null; }

ask() { # name, prompt, secret
    local value="${!1:-}"
    if [ -z "$value" ]; then
        # piped into bash, stdin is this script: the answers come from the terminal
        has_terminal || die "$1 is not set (and there is no terminal to ask on)"
        if [ "${3:-}" = secret ]; then
            read -rsp "$2: " value </dev/tty 2>/dev/tty; echo
        else
            read -rp "$2: " value </dev/tty 2>/dev/tty
        fi
    fi
    [ -n "$value" ] || die "$1 is needed"
    printf -v "$1" '%s' "$value"
}

# a heartbeat for a video nobody has answers 409 to a transcription client, it takes no video. The password goes to
# curl on stdin, not on its command line (where ps shows it)
login_status() {
    local credentials="$BOAT_USER:$BOAT_PASSWORD"
    credentials="${credentials//\\/\\\\}"
    credentials="${credentials//\"/\\\"}"
    printf 'user = "%s"\n' "$credentials" |
        curl -sS -K - -o /dev/null -w '%{http_code}' -X POST --max-time 30 \
            "$BOAT_URL/boat/api/transcription/none/heartbeat?client=$CLIENT_NAME"
}

login() {
    local name status given_url="${BOAT_URL:-}" given_user="${BOAT_USER:-}" given_password="${BOAT_PASSWORD:-}" given_name="${CLIENT_NAME:-}"
    # what is given now goes before what was saved
    # shellcheck disable=SC1090 # written below
    if [ -f "$CONFIG" ]; then . "$CONFIG"; fi
    BOAT_URL="${given_url:-${BOAT_URL:-}}"
    BOAT_USER="${given_user:-${BOAT_USER:-}}"
    BOAT_PASSWORD="${given_password:-${BOAT_PASSWORD:-}}"
    CLIENT_NAME="${given_name:-${CLIENT_NAME:-$(hostname | tr -c 'A-Za-z0-9._@\n-' '-' | cut -c1-64)}}"
    while true; do
        ask BOAT_URL "boat's address (e.g. https://boat.example.org)"
        BOAT_URL="${BOAT_URL%/}"
        BOAT_URL="${BOAT_URL%/boat}"
        case "$BOAT_URL" in http://*|https://*) ;; *) die "BOAT_URL starts with https:// (or http://)" ;; esac
        ask BOAT_USER "user"
        ask BOAT_PASSWORD "password" secret
        status=$(login_status) || die "boat can't be reached at $BOAT_URL"
        case "$status" in
            409) break ;;
            401)
                has_terminal || die "boat doesn't take this user and password"
                echo "boat doesn't take this user and password, once more:" >&2
                BOAT_USER=""
                BOAT_PASSWORD="" ;;
            403) die "$BOAT_USER isn't a transcription client: add one on boat's admin page (Manage users, Add user, group Transcription client)" ;;
            404) die "no transcription api at $BOAT_URL/boat/api/transcription: is boat up to date?" ;;
            *) die "boat answered HTTP $status at $BOAT_URL" ;;
        esac
    done
    echo "login ok"
    # only this user may read it, the password is in it
    (
        umask 077
        : >"$CONFIG"
        chmod 600 "$CONFIG"
        for name in BOAT_URL BOAT_USER BOAT_PASSWORD CLIENT_NAME; do printf '%s=%q\n' "$name" "${!name}"; done >"$CONFIG"
    )
    export BOAT_URL BOAT_USER BOAT_PASSWORD CLIENT_NAME
}

# --- the installation -----------------------------------------------------------------------------------------------
check_platform() {
    case "$(uname -s)" in
        Linux)
            if ! getconf GNU_LIBC_VERSION >/dev/null 2>&1; then
                die "this Linux has no glibc (Alpine?), which the packages need: use Docker, see start_transcription_client.sh"
            fi ;;
        Darwin) ;;
        *) die "only Linux and macOS (on Windows run it in WSL)" ;;
    esac
    case "$(uname -m)" in x86_64|amd64|arm64|aarch64) ;; *) die "no packages for $(uname -m)" ;; esac
}

has_nvidia() {
    [ "$(uname -s)" = Linux ] && [ "$(uname -m)" = x86_64 ] &&
        command -v nvidia-smi >/dev/null && nvidia-smi -L >/dev/null 2>&1
}

has_apple_chip() { [ "$(uname -s)" = Darwin ] && [ "$(uname -m)" = arm64 ]; }

fetch() { curl -fsSL --retry 3 -o "$HOME_DIR/$1.new" "$SOURCE/$1" && mv "$HOME_DIR/$1.new" "$HOME_DIR/$1"; }

install_client() {
    local uv file
    # uv brings a Python of its own, all of it stays in the folder
    export UV_PYTHON_INSTALL_DIR="$HOME_DIR/python" UV_CACHE_DIR="$HOME_DIR/cache" UV_NO_CONFIG=1
    uv="$HOME_DIR/uv/uv"
    if [ ! -x "$uv" ]; then
        if command -v uv >/dev/null; then
            uv=uv
        else
            echo "installing uv"
            curl -fsSL --retry 3 https://astral.sh/uv/install.sh | UV_UNMANAGED_INSTALL="$HOME_DIR/uv" sh >"$HOME_DIR/install.log" 2>&1 ||
                { tail -n 5 "$HOME_DIR/install.log" >&2; die "uv couldn't be installed"; }
        fi
    fi
    for file in transcriber.py requirements.txt requirements-gpu.txt requirements-mlx.txt contribute.sh; do
        fetch "$file" || die "$SOURCE/$file couldn't be downloaded"
    done
    chmod +x "$HOME_DIR/contribute.sh"
    set -- -r "$HOME_DIR/requirements.txt"
    if has_nvidia; then set -- "$@" -r "$HOME_DIR/requirements-gpu.txt"; fi
    echo "installing faster-whisper (a few minutes the first time)"
    if [ ! -x "$PYTHON" ]; then
        "$uv" venv -q --clear --managed-python --python 3.12 "$HOME_DIR/venv" || die "Python couldn't be installed"
    fi
    "$uv" pip install -q --only-binary :all: --python "$PYTHON" "$@" || die "the packages couldn't be installed"
    if has_apple_chip; then
        # torch is several hundred MB, mlx-whisper only converts models with it
        echo "torch; sys_platform == 'never'" >"$HOME_DIR/overrides.txt"
        "$uv" pip install -q --only-binary :all: --python "$PYTHON" --override "$HOME_DIR/overrides.txt" \
            -r "$HOME_DIR/requirements.txt" -r "$HOME_DIR/requirements-mlx.txt" ||
            echo "note: MLX couldn't be installed (it needs macOS 13.5 or newer), this uses the cpu" >&2
    fi
}

# where pip puts the CUDA libraries
cuda_libraries() {
    local folder all=""
    for folder in "$HOME_DIR"/venv/lib/python3*/site-packages/nvidia/*/lib; do
        if [ -d "$folder" ]; then all="$all$folder:"; fi
    done
    echo "$all${LD_LIBRARY_PATH:-}"
}

# Loads the model and transcribes a few seconds of noise. A process of its own for each try: a missing or wrong CUDA
# library ends the process, it doesn't raise an error.
works() {
    (cd "$HOME_DIR" && "$PYTHON" - <<'PYTHON_TEST'
import os

import numpy
import transcriber

noise = numpy.random.default_rng(1).normal(0, 0.05, 5 * transcriber.SAMPLING_RATE).astype("float32")
transcriber.load_whisper().try_out(noise)
# without the clean-up of Python: MLX can abort in it, after it has transcribed
os._exit(0)
PYTHON_TEST
    ) >"$HOME_DIR/test.log" 2>&1
}

# A client which fails on this computer would use up the attempts of one video after the other: the first setting
# which works here is taken, before a video is.
choose_device() {
    local tries try given_model="${WHISPER_MODEL:-}"
    if [ -n "${WHISPER_DEVICE:-}" ] && [ "$WHISPER_DEVICE" != auto ]; then
        tries="$WHISPER_DEVICE:${WHISPER_COMPUTE:-}"
    elif has_nvidia; then
        # float16 needs a GTX 16 or newer, int8 less of the gpu's memory
        if [ -n "${WHISPER_COMPUTE:-}" ]; then tries="cuda:$WHISPER_COMPUTE cpu:"
        else tries="cuda:float16 cuda:int8_float16 cuda:int8_float32 cpu:int8"; fi
    elif has_apple_chip; then
        tries="mlx: cpu:${WHISPER_COMPUTE:-int8}"
    else
        tries="cpu:${WHISPER_COMPUTE:-int8}"
        if [ -e /dev/kfd ]; then
            echo "note: an AMD gpu only works with Docker (start_transcription_client.sh --amd), this uses the cpu"
        fi
    fi
    export HF_HOME="$HOME_DIR/models" PYTHONUNBUFFERED=1
    LD_LIBRARY_PATH=$(cuda_libraries)
    export LD_LIBRARY_PATH
    for try in $tries; do
        export WHISPER_DEVICE="${try%%:*}" WHISPER_COMPUTE="${try#*:}"
        if [ -n "$given_model" ]; then WHISPER_MODEL="$given_model"
        elif [ "$WHISPER_DEVICE" = cpu ]; then WHISPER_MODEL=small
        else WHISPER_MODEL=large-v3-turbo; fi
        export WHISPER_MODEL
        echo "trying $WHISPER_MODEL on $WHISPER_DEVICE${WHISPER_COMPUTE:+ ($WHISPER_COMPUTE)}, the first time it downloads the model"
        if works; then return; fi
        echo "  doesn't work here: $(tail -n 1 "$HOME_DIR/test.log")"
    done
    die "whisper doesn't run on this computer, see $HOME_DIR/test.log"
}

# --- keeping the computer awake -------------------------------------------------------------------------------------
# a sleeping computer loses its video after 10 minutes; ends with the client
keep_awake() {
    local pid=$1 holder
    # shellcheck disable=SC2016 # expanded by the bash of the loop, $0 is the pid
    local wait_loop='while kill -0 "$0" 2>/dev/null; do sleep 5; done'
    if command -v systemd-inhibit >/dev/null; then
        nohup systemd-inhibit --what=sleep:idle:handle-lid-switch --mode=block --who=boat-transcriber \
            --why="transcribing videos for boat" bash -c "$wait_loop" "$pid" </dev/null >/dev/null 2>&1 &
    elif command -v caffeinate >/dev/null; then
        # macOS: no idle sleep, no system sleep on power; a closed lid still sleeps
        nohup caffeinate -i -s bash -c "$wait_loop" "$pid" </dev/null >/dev/null 2>&1 &
    else
        echo "note: keep the computer from sleeping yourself, it would lose its video" >&2
        return
    fi
    holder=$!
    sleep 1
    if kill -0 "$holder" 2>/dev/null; then
        echo "the computer stays awake while the client runs (BOAT_ALLOW_SLEEP=1 to let it sleep)"
    else
        echo "note: keeping the computer awake was refused, it may sleep and lose its video" >&2
    fi
}

# --- the commands ---------------------------------------------------------------------------------------------------
start() {
    local pid
    command -v curl >/dev/null || die "curl is not installed"
    check_platform
    mkdir -p "$HOME_DIR"
    login
    if stop_client; then echo "stopped the running client, it is updated"; fi
    install_client
    choose_device
    # nice: the computer is still used for other things
    nohup nice -n 10 "$PYTHON" "$HOME_DIR/transcriber.py" </dev/null >"$LOG" 2>&1 &
    pid=$!
    echo "$pid" >"$PID_FILE"
    sleep 2
    running_pid >/dev/null || { tail -n 5 "$LOG" >&2; die "the client ended, see $LOG"; }
    [ -n "${BOAT_ALLOW_SLEEP:-}" ] || keep_awake "$pid"
    cat <<TEXT

Thank you! $CLIENT_NAME transcribes for boat in the background now: $WHISPER_MODEL on $WHISPER_DEVICE.

  what it does    $HOME_DIR/contribute.sh logs
  stop it         $HOME_DIR/contribute.sh stop
  start again     $HOME_DIR/contribute.sh        (also after a reboot, it doesn't start by itself)
  remove it       $HOME_DIR/contribute.sh uninstall
TEXT
}

status() {
    local pid
    if pid=$(running_pid); then echo "running (pid $pid)"; else echo "not running"; fi
    if [ -f "$LOG" ]; then tail -n 5 "$LOG"; fi
}

uninstall() {
    [ -d "$HOME_DIR" ] || { echo "nothing is installed"; return; }
    # only a folder this script made, and in it only what it put there
    [ -f "$CONFIG" ] || die "$HOME_DIR isn't an installation of the client"
    stop_client || true
    rm -rf "${HOME_DIR:?}"/{venv,python,cache,uv,models,__pycache__}
    rm -f "${HOME_DIR:?}"/{pid,transcriber.py,requirements.txt,requirements-gpu.txt,requirements-mlx.txt,overrides.txt,contribute.sh,transcriber.log,install.log,test.log,config}
    rmdir "$HOME_DIR" 2>/dev/null || echo "note: $HOME_DIR has other files, they are kept"
    echo "removed"
}

# in a function, called on the last line: a download cut off midway runs nothing
main() {
    case "${1:-start}" in
        start) start ;;
        stop) if stop_client; then echo "stopped"; else echo "not running"; fi ;;
        status) status ;;
        logs) [ -f "$LOG" ] || die "no log yet"; exec tail -n 20 -f "$LOG" ;;
        uninstall) uninstall ;;
        *) die "unknown command $1 (start, stop, status, logs or uninstall)" ;;
    esac
}

main "$@"
