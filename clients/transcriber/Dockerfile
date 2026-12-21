# The transcription client of boat. CPU: docker build -t boat-transcriber .
# GPU (NVIDIA, CUDA 12): docker build --build-arg GPU=true -t boat-transcriber:gpu . and run it with --gpus all
FROM python:3.13-slim

ARG GPU=false
WORKDIR /app
COPY requirements.txt requirements-gpu.txt ./
RUN pip install --no-cache-dir -r requirements.txt \
    && if [ "$GPU" = "true" ]; then pip install --no-cache-dir -r requirements-gpu.txt; fi
# where pip puts the CUDA libraries, unused without them
ENV LD_LIBRARY_PATH=/usr/local/lib/python3.13/site-packages/nvidia/cublas/lib:/usr/local/lib/python3.13/site-packages/nvidia/cudnn/lib
COPY transcriber.py ./

RUN useradd --create-home transcriber && mkdir /models && chown transcriber /models
USER transcriber
# the models are downloaded once, keep them in a volume
ENV HF_HOME=/models PYTHONUNBUFFERED=1
VOLUME /models
CMD ["python", "transcriber.py"]
