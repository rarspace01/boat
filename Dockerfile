# ffprobe reads the videos (duplicates, missing subtitles), ffmpeg decodes their sound for ffsubsync. A static build is
# one file each instead of the ~240 packages the ffmpeg package needs.
# It is a full build (dav1d for AV1, VVC, EVC, AVS2/3, ...) for amd64 and arm64.
FROM mwader/static-ffmpeg:9.1 AS ffmpeg
# rclone from its official image (a static binary for amd64 and arm64) instead of piping install.sh from the internet,
# so the version is pinned and dependabot updates it
FROM rclone/rclone:1.76.1 AS rclone

FROM eclipse-temurin:25-jre
COPY --from=ffmpeg /ffmpeg /ffprobe /usr/local/bin/
COPY --from=rclone /usr/local/bin/rclone /usr/local/bin/
HEALTHCHECK --start-period=30s CMD curl --fail http://localhost:8080 || exit 1
SHELL ["/bin/bash", "-c"]
# mkvtoolnix has mkvpropedit, which writes the language a transcription client heard into a mkv
RUN apt-get update && apt-get install -y --no-install-recommends ca-certificates curl dnsutils mkvtoolnix tmux python3 python3-venv \
    && rm -rf /var/lib/apt/lists/*
# ffsubsync syncs the subtitles found by id (of another release) to the speech of the video, in a venv of its own
RUN python3 -m venv /opt/ffsubsync \
    && /opt/ffsubsync/bin/pip install --no-cache-dir ffsubsync==0.5.1 \
    && ln -s /opt/ffsubsync/bin/ffsubsync /usr/local/bin/ffsubsync
RUN useradd -ms /bin/bash boatuser
USER boatuser
WORKDIR /home/boatuser
RUN mkdir -p /home/boatuser/tmp /home/boatuser/data && touch /home/boatuser/tmp/htpasswd
# the caches of the TMDB/TVDB lookups (up to 20k) and of what ffprobe read of the videos, kept by a new container
# (a restart, an update of the image) only if the volume is named, e.g. -v boat-data:/home/boatuser/data (runDockeredBoat.sh)
ENV CACHE_DIR=/home/boatuser/data
VOLUME /home/boatuser/data
# both are plain http (boat logs in with Basic auth, webdav with the users of ~/tmp/htpasswd): publish them behind https
EXPOSE 8080 8081
CMD tmux new -d 'rclone serve webdav /PFDB --read-only --addr :8081 --baseurl /PFDB --htpasswd /home/boatuser/tmp/htpasswd' && tmux new -d 'rclone serve webdav /PDB --read-only --addr :8082 --htpasswd /home/boatuser/tmp/htpasswd'  && curl -fL -o boat.jar https://github.com/rarspace01/boat/releases/latest/download/boat.jar && curl -fL -o boat.jar.sha256 https://github.com/rarspace01/boat/releases/latest/download/boat.jar.sha256 && sha256sum -c boat.jar.sha256 && chmod +x boat.jar && java -jar boat.jar
