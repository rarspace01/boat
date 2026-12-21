# boat transcriber

Transcribes the videos boat queues (admin panel, *Missing subtitles*, *Transcription*) with
[faster-whisper](https://github.com/SYSTRAN/faster-whisper) and sends the subtitles back, which boat writes next to the
videos. Run as many as you have machines for, each works on another video.

It needs a user with the role `TRANSCRIBER` (admin panel, *Add transcription client*) and to reach boat, nothing
else: boat sends it the sound of the video (16 kHz mono FLAC, about 150–200 MB for a two hour film).

## Start it

On Linux or macOS with Docker, the script picks the image for the machine (NVIDIA gpu, AMD gpu or cpu), checks the
login with boat and starts the client; it asks for boat's address, the user and its password:

```shell
curl -fsSLO https://raw.githubusercontent.com/rarspace01/boat/main/clients/transcriber/start_transcription_client.sh
bash start_transcription_client.sh
```

`--nvidia`, `--amd` or `--cpu` choose the image, `--model` the model (default `large-v3-turbo` on a gpu, `small` on a
cpu), `--language` the spoken language, `--dry-run` only prints the command. Started again it replaces the client
running; `docker logs -f boat-transcriber` follows it, `docker rm -f boat-transcriber` stops it. The cpu image is
built for x86-64 and ARM (Apple silicon, Raspberry Pi), the gpu images for x86-64.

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
| `CLIENT_NAME` | host name | tells several clients of one user apart on the page of boat |
| `WHISPER_MODEL` | `large-v3-turbo` | `small` or `medium` are much faster on a cpu, `large-v3` is the most accurate |
| `WHISPER_DEVICE` | `auto` | `cpu` or `cuda` (NVIDIA and AMD), auto takes the gpu if there is one |
| `WHISPER_COMPUTE` | `int8` on a cpu, `float16` on a gpu | |
| `WHISPER_LANGUAGE` | detected per video | the spoken language, if all videos have the same |
| `WHISPER_THREADS` | all cores | |
| `POLL_SECONDS` | `60` | the wait when there is nothing to do |

boat reads the whole video to extract its sound, two at a time; a client which has to wait for its turn keeps its
video by its heartbeat. A client stopped in the middle of a video (`docker stop` waits 10 seconds, then kills it) or a
crashed one loses the video to the next client after 10 minutes without a heartbeat.

## Tests

`python3 -m unittest -v test_transcriber test_start_script` (standard library only, faster-whisper isn't needed; the
script's tests need bash and curl and run it with a fake docker).
