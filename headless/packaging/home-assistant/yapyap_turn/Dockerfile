FROM docker.io/library/alpine:3.24
RUN apk add --no-cache coturn jq
COPY run.sh /run.sh
CMD ["/bin/sh", "/run.sh"]
