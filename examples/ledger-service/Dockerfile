# A stand-in service that only reads its database settings from the environment; the smoke test logs in with the synced credentials
FROM busybox:1.37
ARG VERSION=v1
RUN mkdir -p /www && echo "ledger-service ${VERSION}" > /www/index.html && echo ok > /www/healthz
USER 65534
EXPOSE 8080
CMD ["httpd", "-f", "-p", "8080", "-h", "/www"]
