# The transcription client of boat. CPU: docker build -t boat-transcriber .
# GPU (NVIDIA, CUDA 12): docker build --build-arg GPU=true -t boat-transcriber:gpu . and run it with --gpus all
FROM python:3.13-slim

ARG GPU=false
WORKDIR /app
COPY requirements.txt requirements-gpu.txt ./
RUN pip install --no-cache-dir -r requirements.txt
# a layer per CUDA library (about 0.6 and 0.8 GB): docker pulls the layers in parallel, one of them over one connection
RUN if [ "$GPU" = "true" ]; then pip install --no-cache-dir $(grep '^nvidia-cublas' requirements-gpu.txt); fi
RUN if [ "$GPU" = "true" ]; then pip install --no-cache-dir -r requirements-gpu.txt; fi
# where pip puts the CUDA libraries, unused without them
ENV LD_LIBRARY_PATH=/usr/local/lib/python3.13/site-packages/nvidia/cublas/lib:/usr/local/lib/python3.13/site-packages/nvidia/cudnn/lib

RUN useradd --create-home transcriber && mkdir /models && chown transcriber /models
USER transcriber
# the models are downloaded once, keep them in a volume
ENV HF_HOME=/models PYTHONUNBUFFERED=1
VOLUME /models
# last and a layer of its own (--link): a change of it alone builds and uploads nothing but this layer
COPY --link transcriber.py /app/
CMD ["python", "transcriber.py"]
