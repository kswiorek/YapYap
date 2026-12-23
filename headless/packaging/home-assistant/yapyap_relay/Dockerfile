# The relay's image with its state in the add-on's persistent /data (kept across updates and in backups): the data
# directory and, beside it, the key file. The onboarding invite (QR and code) is printed to the add-on's log.
FROM ghcr.io/kswiorek/yapyap-relay:0.4.0
USER root
ENV JAVA_OPTS="-XX:SharedArchiveFile=/data/relay.jsa -XX:+AutoCreateSharedArchive -Xlog:cds=off"
CMD ["run", "--data-dir", "/data/relay", "--key-file", "/data/keys/keyring"]
