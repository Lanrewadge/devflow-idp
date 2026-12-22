# A tiny stand-in service: HEALTHY=false builds a release whose readiness check fails, to show the automatic rollback
FROM busybox:1.37
ARG VERSION=v1
ARG HEALTHY=true
RUN mkdir -p /www \
    && echo "payment-service ${VERSION}" > /www/index.html \
    && if [ "$HEALTHY" = "true" ]; then echo ok > /www/healthz; fi
USER 65534
EXPOSE 8080
CMD ["httpd", "-f", "-p", "8080", "-h", "/www"]
