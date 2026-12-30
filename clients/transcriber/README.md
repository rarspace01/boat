# boat transcriber

Transcribes the videos boat queues (admin panel, *Missing subtitles*, *Transcription*) with
[faster-whisper](https://github.com/SYSTRAN/faster-whisper) and sends the subtitles back, which boat writes next to the
videos. Run as many as you have machines for, each works on another video.

It needs a user with the role `TRANSCRIBER` (admin panel, *Manage users*, *Add user* with the group *Transcription client*) and to reach boat, nothing
else: boat sends it the sound of the video (16 kHz mono FLAC, about 150–200 MB for a two hour film).

## Contribute a computer with one command

On any Linux or macOS computer, without Docker, root or Python:

```shell
BOAT_URL=https://boat.example.org BOAT_USER=whisper BOAT_PASSWORD=... bash -c "$(curl -fsSL https://raw.githubusercontent.com/rarspace01/boat/main/clients/transcriber/contribute.sh)"
```

With the address, user and password of a transcription client (step 1 below) in front, it asks nothing. It installs
everything into `~/.boat-transcriber`, tries out whisper and starts the client in the background, with a low priority
and keeping the computer awake. What is left out it asks for, e.g. the password, which then isn't in the shell's history.

The values have to reach `bash`: in `BOAT_URL=... curl ... | bash` only `curl` would get them.

| | |
|---|---|
| `~/.boat-transcriber/contribute.sh` | updates and starts it again, also after a reboot (it doesn't start by itself), without asking |
| `… contribute.sh status`, `logs` | whether it runs, what it does |
| `… contribute.sh stop` | stops it, its video goes to another client after 10 minutes |
| `… contribute.sh uninstall` | stops it and deletes all it installed |

- **NVIDIA** (Linux x86-64, also in WSL 2) needs only the driver, not the Container Toolkit. It takes `large-v3-turbo`,
  with less memory (`int8_float16`) or on the cpu if the gpu can't do it. **AMD** gpus need Docker (below).
- **A Mac with an Apple chip** (M1 or newer, macOS 13.5 or newer) uses its gpu with `large-v3-turbo`, through
  [MLX](https://github.com/ml-explore/mlx-examples/tree/main/whisper); if that doesn't work, its cpu.
- **A Mac with an Intel chip** and a computer without a gpu use the cpu with the model `small`; `WHISPER_MODEL=medium` in front takes
  another one, as with every [setting](#settings).
- It needs about 1.5 GB of disk, 5 GB with an NVIDIA gpu. Linux without glibc (Alpine) needs Docker.
- The password is kept in `~/.boat-transcriber/config`, readable by that user only. Whoever has it can fetch the sound
  and the file names of the queued videos: give each person a user of their own, to be able to remove one.

## Set up a client with Docker

1. **In boat:** open *Manage users* on the admin page and fill in *Add user* with the group *Transcription client* (a user name such as `whisper` and a
   password). That user can only fetch videos to transcribe, their sound, and send the subtitles back: it can't open
   boat's pages or the WebDAV of the library, so the password may be stored on a machine you trust less.
2. **On the client machine:** install Docker (Linux or macOS; on Windows in WSL 2, not tried) and, for a gpu:
   - NVIDIA: the driver (CUDA 12) and the
     [NVIDIA Container Toolkit](https://docs.nvidia.com/datacenter/cloud-native/container-toolkit/latest/install-guide.html),
     check with `docker run --rm --gpus all ubuntu nvidia-smi`.
   - AMD (Linux only): the amdgpu driver of the kernel is enough (`/dev/kfd` has to exist); the user running Docker
     needs nothing else, the container gets the devices.
3. **Start it** with the script, it picks the image (NVIDIA gpu, AMD gpu or cpu), checks the login with boat and starts
   the client in the background, restarted with Docker and the machine:

   ```shell
   curl -fsSLO https://raw.githubusercontent.com/rarspace01/boat/main/clients/transcriber/start_transcription_client.sh
   bash start_transcription_client.sh
   ```

   It asks for boat's address as this machine reaches it (e.g. `https://boat.example.org`, with or without `/boat`),
   the user and its password; or give them as `BOAT_URL`, `BOAT_USER` and `BOAT_PASSWORD`, e.g. to run it unattended.
   Options:

   | Option | |
   |---|---|
   | `--nvidia`, `--amd`, `--cpu` | use that image instead of the one found |
   | `--model NAME` | the whisper model, default `large-v3-turbo` on a gpu, `small` on a cpu |
   | `--allow-sleep` | let the machine sleep while the client runs (or `BOAT_ALLOW_SLEEP=1`) |
   | `--name NAME` | the container name, default `boat-transcriber` |
   | `--dry-run` | only print the `docker run` it would do |

   The cpu image is built for x86-64 and ARM (Apple silicon, Raspberry Pi), the gpu images for x86-64.

   Started again, it replaces the container of the same name at once (`docker rm -f`): a video it was working on goes
   to a client again after 10 minutes.

   The machine is kept from sleeping while the client runs, a sleeping one loses its video after 10 minutes: with
   `systemd-inhibit` on Linux (sleep, idle and the lid switch) and `caffeinate` on macOS (idle sleep, and system
   sleep on power; a closed lid still sleeps). It ends with the container, after a reboot Docker starts the client
   again but nothing keeps the machine awake: start the script again then.
4. **Give it work:** admin page, *Missing subtitles*, *Transcription (faster-whisper)*: *Transcribe the … videos*
   queues every video for which no subtitle can be downloaded. The same section shows the queue and the clients which
   asked within the last 10 minutes, by their name (the host name, or `CLIENT_NAME`, with a random part).

   Only videos speaking a language of `SUBTITLE_LANGUAGES` (English by default) are transcribed, or the one the page is
   filtered by. The client listens to five stretches of 30 s of speech spread over the video first (a few seconds) and
   skips a video which speaks another language, nothing, or not clearly one (a wanted language counts from 25 % on, unless
   another one is at 80 % or more); the page counts the skipped ones by
   language. Filtered by that language (e.g. Japanese), the page queues them again.

The first start downloads the model (`large-v3-turbo` about 1.6 GB, `small` about 0.5 GB) into the volume
`whisper-models`, later starts reuse it. Several machines can use the same user, each takes another video.

### Check, update, stop

```shell
docker logs -f boat-transcriber          # "loading … on cuda" means the gpu is used, "on cpu" it isn't
bash start_transcription_client.sh       # again: pulls the newest image and replaces the client (new model, password)
docker rm -f boat-transcriber            # stops and removes it
```

A video stopped in the middle goes to the next client after 10 minutes; nothing else has to be cleaned up.

A restart of boat doesn't cost the video: while boat can't be reached (or answers 502, 503 or 504), the client asks
again every 15 seconds for up to 9 minutes, with the sound it is fetching or the finished subtitle it is uploading;
boat keeps the video for it that long. The same goes for a library which is mounted after boat started. Only then does it give up on the video, which goes to a client again.

### When it doesn't work

| Message | |
|---|---|
| `boat doesn't take this user and password` | wrong password, reset it under *Manage users* on the admin page |
| `… isn't a transcription client` | the user is a normal one: add another under *Manage users* with *Add user* and the group *Transcription client* |
| `no transcription api at …` | boat is older than the client, or the address points somewhere else |
| `boat can't be reached at …` | the address, or a firewall between the machine and boat |
| `an NVIDIA gpu is there, but not the NVIDIA Container Toolkit` | install the toolkit (step 2), it runs on the cpu meanwhile |
| `no /dev/kfd` | the amdgpu driver isn't loaded, or not Linux |
| `the … image is only built for x86-64` | use `--cpu` on ARM |
| `systemd-inhibit was refused` | over ssh logind may want a login on the machine itself; it runs, but the machine may sleep |
| log: `boat is busy with the sound of other videos` | boat extracts three at a time (`TRANSCRIPTION_MAX_EXTRACTIONS`), the client asks again every 10 s |
| log or page: `the library is empty, it may not be mounted yet` | boat's side: the folder of `RCLONEDIR` is there, but its mount isn't; the client asks again |
| page: `RCLONEDIR is not a local folder` / `ffmpeg is not installed` | boat's side: it needs the library as a folder and ffmpeg to send the sound |

## Docker

```shell
# cpu
docker run -d --restart unless-stopped --name boat-transcriber \
  -e BOAT_URL=https://boat.example.org -e BOAT_USER=whisper -e BOAT_PASSWORD=... \
  -v whisper-models:/models ghcr.io/rarspace01/boat-transcriber:latest

# NVIDIA gpu (CUDA 12 driver and the NVIDIA Container Toolkit on the host)
docker run -d --restart unless-stopped --name boat-transcriber --gpus all \
  -e BOAT_URL=https://boat.example.org -e BOAT_USER=whisper -e BOAT_PASSWORD=... \
  -v whisper-models:/models ghcr.io/rarspace01/boat-transcriber:gpu

# AMD gpu (ROCm, the amdgpu driver of the host; the group id of render differs per host, hence getent)
docker run -d --restart unless-stopped --name boat-transcriber \
  --device /dev/kfd --device /dev/dri --group-add video --group-add "$(getent group render | cut -d: -f3)" \
  -e BOAT_URL=https://boat.example.org -e BOAT_USER=whisper -e BOAT_PASSWORD=... \
  -v whisper-models:/models ghcr.io/rarspace01/boat-transcriber:rocm
```

The AMD image has ROCm 7.2 with the ROCm build of CTranslate2, built for RDNA 2, 3, 3.5 and 4: Radeon RX 6000, 7000
and 9000, Radeon PRO W6000/W7000 and the Ryzen AI iGPUs (gfx1030–gfx1035, gfx1100–gfx1103, gfx1150, gfx1151, gfx1200,
gfx1201). A card of those generations with another gfx number may work with `-e HSA_OVERRIDE_GFX_VERSION=11.0.0` (RDNA 3)
or `10.3.0` (RDNA 2); the data center gpus (Instinct) and older Radeons are not supported. The image is about 3 GB,
ROCm's math libraries are that big. The log says `on cuda` when the gpu is used (CTranslate2 calls AMD gpus that too),
`on cpu` when it isn't found.

To build it yourself: `docker build -t boat-transcriber .`, for NVIDIA `docker build --build-arg GPU=true -t boat-transcriber:gpu .`,
for AMD `docker build -f Dockerfile.rocm -t boat-transcriber:rocm .`.
The model is downloaded on the first start and kept in the volume.

## The language of the video

The client tells boat which language it heard, how sure it is and its whisper model. From 80 % on boat keeps it and writes it into the
audio track of the video (see boat's README). An older client doesn't tell how sure it is: its videos are transcribed, but not tagged.

## Without Docker

```shell
python3 -m venv venv && venv/bin/pip install -r requirements.txt   # + requirements-gpu.txt for NVIDIA
BOAT_URL=https://boat.example.org BOAT_USER=whisper BOAT_PASSWORD=... venv/bin/python transcriber.py
```

For AMD without Docker, install ROCm 7.2 (`hip-runtime-amd hipblas hiprand`) and then the wheel of your Python from
`rocm-python-wheels-Linux.zip` of the [CTranslate2 release](https://github.com/OpenNMT/CTranslate2/releases/tag/v4.9.4)
in place of the one of PyPI (`pip install --no-deps --force-reinstall ctranslate2-4.9.4-cp3XX-...whl`), as Dockerfile.rocm does.

## Settings

| Variable | Default | |
|---|---|---|
| `BOAT_URL` | | **required**, boat as this machine reaches it |
| `BOAT_USER`, `BOAT_PASSWORD` | | **required**, the user with the role `TRANSCRIBER` |
| `CLIENT_NAME` | host name | tells several clients of one user apart on the page of boat. A random part is added at each start (`my-pc-3fa91c`), so clients started with the same name, e.g. copies of a notebook, don't get in each other's way. The video of a client which was killed is therefore only given to the next one after 10 minutes |
| `WHISPER_MODEL` | `large-v3-turbo` | `small` or `medium` are much faster on a cpu, `large-v3` is the most accurate |
| `WHISPER_DEVICE` | `auto` | `cpu`, `cuda` (NVIDIA and AMD) or `mlx` (the gpu of an Apple chip, needs `requirements-mlx.txt`); auto takes a `cuda` gpu if there is one, `contribute.sh` tries `mlx` as well |
| `WHISPER_COMPUTE` | `int8` on a cpu, `float16` on a gpu | |
| `WHISPER_THREADS` | all cores | |
| `WHISPER_BATCH` | `auto` | how many stretches of up to 30 s of speech are transcribed at once: auto takes as many as fit into the gpu memory free once the model is loaded (0.5 GB each and 1 GB to spare, 16 at most; 8 if the driver doesn't tell) and `1` on a cpu. `1`: one after the other, each knows the text before it. A number is taken as it is; either is halved when the memory runs out. Not for `mlx` |
| `WHISPER_COMPARE` | `0` | for that many videos after the start the log tells how the batch differs from one after the other: the time, how much of the text is alike, the lines only one of them has, with their times to listen to them, and the three minutes which differ most; and the lines a more sensitive voice detection adds. The subtitle stays the one of the batch. Takes several times as long, only with a batch |
| `POLL_SECONDS` | `60` | the wait when there is nothing to do |
| `IDLE_EXIT_ATTEMPTS` | `0` | the client ends once boat had no video that many times in a row (`POLL_SECONDS` apart); 0: it runs until stopped. Leave it unset with a Docker restart policy, which starts it again. `modal_transcriber.py` sets 3 |
| `UNREACHABLE_EXIT_SECONDS` | `300` | it ends as well after that long without reaching boat, only with `IDLE_EXIT_ATTEMPTS` above 0 |
| `PREFETCH` | `auto` | `on` or `off`: fetch the sound of the next video and find its speech (on the cpu) while one is transcribed, auto is on with a gpu (it would wait for boat to read the video otherwise) and off on a cpu; it holds a second video's sound, about 0.5 GB more memory for a two hour film |
| `GPU_LOG_SECONDS` | `60` | how often the log tells how busy each NVIDIA gpu was, its memory and how busy the cpu was; `0`: never. Often idle with a cpu which isn't busy: the gpu has room for more |
| `GPU_CLIENTS` | all | with several gpus the client works on each as a client of its own, `CLIENT_NAME-3fa91c-gpu0`, `-gpu1` …; this many gpus at most |

boat reads the whole video to extract its sound, three at a time (`TRANSCRIPTION_MAX_EXTRACTIONS`); a client which has to wait for its turn keeps its
video by its heartbeat. A gpu client takes its next video when it has the sound of the current one and fetches its
sound meanwhile (`PREFETCH`); stopped, it leaves that video to boat, which gives it to the next client after the lease. A client stopped in the middle of a video (`docker stop` waits 10 seconds, then kills it) or a
crashed one loses the video to the next client after 10 minutes without a heartbeat, or 3 minutes after it was started again under
the same name.

## Tests

`python3 -m unittest -v test_transcriber test_start_script test_contribute` (standard library only, faster-whisper isn't
needed; the scripts' tests need bash and curl and run them with a fake docker and uv). The workflow also runs
`contribute.sh` for real on Linux, with `test_contribute_real.sh`, and has it transcribe
`test_speech.mp3` (a sentence synthesized with `pico2wave`). macOS isn't officially supported and not tested by the
workflow; run the script on a Mac to test it there.
