# The relay's image with its state in the add-on's persistent /data (kept across updates and in backups): the data
# directory and, beside it, the key file. The onboarding invite (QR and code) is printed to the add-on's log.
# run.sh writes services.toml, which only relays after 0.4.0 read.
FROM ghcr.io/kswiorek/yapyap-relay:0.4.1-beta2
USER root
ENV JAVA_OPTS="-XX:SharedArchiveFile=/data/relay.jsa -XX:+AutoCreateSharedArchive -Xlog:cds=off"
RUN apt-get update && apt-get install -y --no-install-recommends jq && rm -rf /var/lib/apt/lists/*
COPY run.sh /run.sh
ENTRYPOINT ["/bin/sh", "/run.sh"]
CMD []
