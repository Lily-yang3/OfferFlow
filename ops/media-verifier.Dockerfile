FROM debian@sha256:65d15c0ac2dd6639a130a05ffaf36b9d60697ef8d07125d79aecaaa9871bc97b
COPY trixie /opt/offerflow-packages/trixie
COPY trixie-updates /opt/offerflow-packages/trixie-updates
COPY trixie-security /opt/offerflow-packages/trixie-security
RUN chmod -R a+rX /opt/offerflow-packages \
    && rm -f /etc/apt/sources.list.d/debian.sources \
    && printf '%s\n' \
       'deb [arch=arm64 signed-by=/usr/share/keyrings/debian-archive-keyring.gpg] file:/opt/offerflow-packages/trixie trixie main' \
       'deb [arch=arm64 signed-by=/usr/share/keyrings/debian-archive-keyring.gpg] file:/opt/offerflow-packages/trixie-updates trixie-updates main' \
       'deb [arch=arm64 signed-by=/usr/share/keyrings/debian-archive-keyring.gpg] file:/opt/offerflow-packages/trixie-security trixie-security main' \
       > /etc/apt/sources.list.d/offerflow.list \
    && apt-get update -o Acquire::Languages=none -o Acquire::Retries=0 -o APT::Update::Error-Mode=any \
    && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
       ffmpeg='7:7.1.5-0+deb13u1' poppler-utils='25.03.0-5+deb13u4' \
    && apt-get clean \
    && rm -f /etc/apt/sources.list.d/offerflow.list
ENV LANG=C LC_ALL=C HOME=/tmp
WORKDIR /work
USER 65532:65532
CMD ["ffprobe", "-version"]
