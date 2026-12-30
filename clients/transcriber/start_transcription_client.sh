#!/usr/bin/env bash
# Starts the transcription client of boat in Docker, with the image that fits this machine: NVIDIA gpu, AMD gpu or cpu.
#
#   ./start_transcription_client.sh                 asks for what it needs
#   BOAT_URL=https://boat.example.org BOAT_USER=whisper BOAT_PASSWORD=... ./start_transcription_client.sh
#
# Options:
#   --nvidia | --amd | --cpu   use that image instead of the one found
#   --model NAME               the whisper model (default: large-v3-turbo on a gpu, small on a cpu)
#   --name NAME                the container name (default: boat-transcriber), a container of that name is replaced
#   --allow-sleep              let the machine sleep while the client runs (or BOAT_ALLOW_SLEEP=1)
#   --dry-run                  only print what it would run
#
# A client started again (a new model, a new password) replaces the one running. Stop it: docker rm -f boat-transcriber
# The spoken languages to transcribe are boat's (SUBTITLE_LANGUAGES), videos in others are skipped.
set -euo pipefail

IMAGE=ghcr.io/rarspace01/boat-transcriber
name=boat-transcriber
kind=""
model=""
allow_sleep=${BOAT_ALLOW_SLEEP:+true}
allow_sleep=${allow_sleep:-false}
dry_run=false

die() { echo "error: $*" >&2; exit 1; }

while [ $# -gt 0 ]; do
    case "$1" in
        --nvidia) kind=nvidia ;;
        --amd) kind=amd ;;
        --cpu) kind=cpu ;;
        --model) model="${2:?--model needs a name}"; shift ;;
        --language) die "--language is gone: boat says which spoken languages it wants (SUBTITLE_LANGUAGES), the others are skipped" ;;
        --name) name="${2:?--name needs a name}"; shift ;;
        --allow-sleep) allow_sleep=true ;;
        --dry-run) dry_run=true ;;
        -h|--help) sed -n '2,15p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
        *) die "unknown option $1 (see --help)" ;;
    esac
    shift
done

command -v docker >/dev/null || die "docker is not installed"
if ! $dry_run; then
    docker info >/dev/null 2>&1 || die "docker isn't running, or this user may not use it (sudo, or the docker group)"
fi

# --- the gpu --------------------------------------------------------------------------------------------------------
detect() {
    # NVIDIA: the driver and the NVIDIA Container Toolkit (the runtime docker uses for --gpus)
    if command -v nvidia-smi >/dev/null && nvidia-smi -L >/dev/null 2>&1; then
        if docker info --format '{{json .Runtimes}}' 2>/dev/null | grep -q nvidia; then
            echo nvidia; return
        fi
        echo "note: an NVIDIA gpu is there, but not the NVIDIA Container Toolkit, so docker can't use it: the cpu is used" >&2
        echo "      (install it: https://docs.nvidia.com/datacenter/cloud-native/container-toolkit/latest/install-guide.html)" >&2
    fi
    # AMD: the amdgpu driver with ROCm's kernel interface, on Linux only
    if [ -e /dev/kfd ] && [ -d /dev/dri ]; then
        echo amd; return
    fi
    echo cpu
}
if [ -z "$kind" ]; then
    kind=$(detect)
    echo "found: $kind"
fi
case "$kind" in
    nvidia) tag=gpu; gpu_args=(--gpus all) ;;
    amd)
        tag=rocm
        [ -e /dev/kfd ] || die "no /dev/kfd: the amdgpu driver isn't loaded (AMD gpus work in Docker on Linux only)"
        render_gid=$(getent group render 2>/dev/null | cut -d: -f3 || true)
        gpu_args=(--device /dev/kfd --device /dev/dri --group-add video)
        [ -n "$render_gid" ] && gpu_args+=(--group-add "$render_gid")
        ;;
    cpu) tag=latest; gpu_args=() ;;
esac
if [ -z "$model" ]; then
    if [ "$kind" = cpu ]; then model=small; else model=large-v3-turbo; fi
fi
# the images are built for x86-64 (and the cpu one for ARM too)
arch=$(uname -m)
if [ "$kind" != cpu ] && [ "$arch" != x86_64 ] && [ "$arch" != amd64 ]; then
    die "the $kind image is only built for x86-64, this is $arch: use --cpu"
fi

# --- boat -----------------------------------------------------------------------------------------------------------
ask() { # name, prompt, secret
    local value="${!1:-}"
    if [ -z "$value" ]; then
        [ -t 0 ] || die "$1 is not set"
        if [ "${3:-}" = secret ]; then read -rsp "$2: " value; echo; else read -rp "$2: " value; fi
    fi
    [ -n "$value" ] || die "$1 is needed"
    printf -v "$1" '%s' "$value"
}
ask BOAT_URL "boat's address, as you open it in the browser (e.g. https://boat.example.org)"
BOAT_URL="${BOAT_URL%/}"
BOAT_URL="${BOAT_URL%/boat}"
case "$BOAT_URL" in http://*|https://*) ;; *) die "BOAT_URL starts with https:// (or http://)" ;; esac
ask BOAT_USER "the user of the transcription client (admin page: Manage users, Add user, group Transcription client)"
ask BOAT_PASSWORD "its password" secret
export BOAT_URL BOAT_USER BOAT_PASSWORD

CLIENT_NAME="${CLIENT_NAME:-$(hostname | tr -c 'A-Za-z0-9._@\n-' '-' | cut -c1-64)}"
export CLIENT_NAME

# The login, before anything starts: a heartbeat for a video nobody has answers 409 to a transcription client, it
# takes no video. The password goes to curl on stdin, not on its command line (where ps shows it).
check_login() {
    command -v curl >/dev/null || { echo "note: no curl, the login isn't checked" >&2; return; }
    local status credentials
    credentials="$BOAT_USER:$BOAT_PASSWORD"
    credentials="${credentials//\\/\\\\}"
    credentials="${credentials//\"/\\\"}"
    status=$(printf 'user = "%s"\n' "$credentials" |
        curl -sS -K - -o /dev/null -w '%{http_code}' -X POST --max-time 30 \
            "$BOAT_URL/boat/api/transcription/none/heartbeat?client=$CLIENT_NAME") || die "boat can't be reached at $BOAT_URL"
    case "$status" in
        409) echo "login ok" ;;
        401) die "boat doesn't take this user and password" ;;
        403) die "$BOAT_USER isn't a transcription client: add one on the admin page (Manage users, Add user, group Transcription client)" ;;
        404) die "no transcription api at $BOAT_URL/boat/api/transcription: is boat up to date?" ;;
        *) die "boat answered HTTP $status at $BOAT_URL" ;;
    esac
}

# --- docker ---------------------------------------------------------------------------------------------------------
# -e NAME without a value takes it from this environment: the password isn't on the command line either
# (the odd expansion: an empty array under set -u breaks the bash 3.2 of macOS)
run=(docker run -d --restart unless-stopped --name "$name" ${gpu_args[@]+"${gpu_args[@]}"}
    -e BOAT_URL -e BOAT_USER -e BOAT_PASSWORD -e CLIENT_NAME -e WHISPER_MODEL="$model" -e PREFETCH -e GPU_CLIENTS -e WHISPER_BATCH -e WHISPER_COMPARE -e GPU_LOG_SECONDS
    -v whisper-models:/models "$IMAGE:$tag")

# --- keeping the machine awake --------------------------------------------------------------------------------------
# A sleeping machine loses its video after 10 minutes. The inhibitor only holds while its command runs, and the
# container runs on after this script: it waits for the container (by id, a replacing one has the same name) and
# ends with it, or when it is removed. It doesn't come back after a reboot, start the script again then.
awake_tool() {
    if command -v systemd-inhibit >/dev/null; then echo systemd-inhibit
    elif command -v caffeinate >/dev/null; then echo caffeinate
    fi
}

keep_awake() {
    local id=$1 tool pid
    # shellcheck disable=SC2016 # expanded by the bash of the loop, $0 is the id
    local wait_loop='while docker container inspect "$0" >/dev/null 2>&1; do docker wait "$0" >/dev/null 2>&1; sleep 5; done'
    tool=$(awake_tool)
    case "$tool" in
        systemd-inhibit)
            nohup systemd-inhibit --what=sleep:idle:handle-lid-switch --mode=block --who=boat-transcriber \
                --why="transcribing videos for boat" bash -c "$wait_loop" "$id" >/dev/null 2>&1 & ;;
        caffeinate)
            # macOS: no idle sleep, no system sleep on power; a closed lid still sleeps
            nohup caffeinate -i -s bash -c "$wait_loop" "$id" >/dev/null 2>&1 & ;;
        *)
            echo "note: neither systemd-inhibit nor caffeinate is there, keep the machine from sleeping yourself" >&2
            return ;;
    esac
    pid=$!
    sleep 1
    if kill -0 "$pid" 2>/dev/null; then
        echo "the machine stays awake while the client runs (--allow-sleep or BOAT_ALLOW_SLEEP=1 to let it sleep)"
    else
        echo "note: $tool was refused (over ssh it may need a login on the machine), the machine may sleep" >&2
    fi
}

if $dry_run; then
    echo "would run:"
    printf ' %q' "${run[@]}"; echo
    if ! $allow_sleep && [ -n "$(awake_tool)" ]; then echo "and keep the machine awake with $(awake_tool) while it runs"; fi
    exit 0
fi

check_login
echo "pulling $IMAGE:$tag"
docker pull -q "$IMAGE:$tag" >/dev/null
if docker container inspect "$name" >/dev/null 2>&1; then
    echo "replacing the container $name"
    docker rm -f "$name" >/dev/null
fi
id=$("${run[@]}")
echo "started $name ($kind, $model). The model is downloaded on the first start, then it takes the first video."
$allow_sleep || keep_awake "$id"
echo "follow it: docker logs -f $name"
