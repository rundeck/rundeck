# Build remco from org fork with CVE fixes applied
###################################################
FROM golang:1.27.5@sha256:69a66737734b5ce5a8fd0d5f4a6f2cfa052d4c5771d9617947b0603680551deb AS remco

# Pinned to a rundeck/remco commit that bumps Go modules past upstream HeavyHorst/remco:
# golang.org/x/net 0.60.0, x/text 0.42.0, x/crypto 0.57.0, grpc 1.83.1,
# go-jose/v4 4.1.6 and klauspost/compress 1.18.7 - see RUN-4857 for the full CVE list.
# Go 1.27.3+ required for CVE-2026-111943 (eMudhra intermediate CA denylist).
ENV REMCO_COMMIT=6e17cec657354da8055c62b57d8238b37314de5d

RUN git clone https://github.com/rundeck/remco.git /tmp/remco && \
    cd /tmp/remco && \
    git checkout $REMCO_COMMIT && \
    GOTOOLCHAIN=auto go build -o /go/bin/remco ./cmd/remco

# Build base container
######################
FROM ubuntu:22.04@sha256:b000e69a50ff940390233025e7a337fb8469b509e2334fa4d018ac30f3e18cdb

ARG TARGETARCH

# Ubuntu apt package name of the runtime. Rundeck requires Java 21.
ARG JRE_VERSION=openjdk-21-jre-headless

ENV DEBIAN_FRONTEND=noninteractive
ENV LANG=C.UTF-8
ENV LC_ALL=C.UTF-8

# Set Bash as default shell
RUN echo "dash dash/sh boolean false" | debconf-set-selections && \
    dpkg-reconfigure dash

# General package configuration
RUN apt-get update && \
    apt-get upgrade -y && \
    apt-get -y --no-install-recommends install \
        acl \
        ca-certificates \
        curl \
        gnupg2 \
        ssh-client \
        sudo \
        uuid-runtime \
        wget \
        unzip && \
    apt-get clean && \
    rm -rf /var/lib/apt/lists/*

# Install the runtime.
RUN set -eux; \
    if [ -z "$JRE_VERSION" ]; then echo "Error: JRE_VERSION is not set"; exit 1; fi; \
    apt-get update; \
    DEBIAN_FRONTEND=noninteractive apt-get -y --no-install-recommends install "$JRE_VERSION"; \
    apt-get clean; \
    rm -rf /var/lib/apt/lists/*

# Fail the build if this JRE still has a DST transition for the Canadian zones
# that moved to permanent time (would shift Quartz schedules by one hour).
COPY TzdbCheck.java /tmp/TzdbCheck.java
RUN java /tmp/TzdbCheck.java && rm /tmp/TzdbCheck.java

# Setup rundeck user
RUN adduser --gid 0 --shell /bin/bash --home /home/rundeck --gecos "" --disabled-password rundeck && \
    chmod 0775 /home/rundeck && \
    passwd -d rundeck && \
    addgroup rundeck sudo && \
    chmod g+w /etc/passwd

# Install Tini
ENV TINI_VERSION=0.19.0
RUN curl -sSL https://github.com/krallin/tini/releases/download/v${TINI_VERSION}/tini-${TARGETARCH} -o /tini && \
    curl -sSL https://github.com/krallin/tini/releases/download/v${TINI_VERSION}/tini-${TARGETARCH}.asc -o /tini.asc && \
    gpg --batch --keyserver hkp://keyserver.ubuntu.com:80 --recv-keys 595E85A6B1B4779EA4DAAEC70B588DFF0527A9B7 && \
    gpg --batch --verify /tini.asc /tini && \
    chmod +x /tini

# Install Remco
COPY --from=remco /go/bin/remco /usr/local/bin/remco

USER rundeck

WORKDIR /home/rundeck
