#!/bin/bash
# Runs inside the image of packaging/linux/Dockerfile. /src is the repository (read-only), /out receives the results.
# The arguments are sbt commands, `installer` by default: native image, its smoke test, then DEB, RPM and tar.gz.
set -euo pipefail

# A copy of the sources, so the build neither writes into the Windows checkout nor mixes its target folders.
rm -rf /work && mkdir -p /work
cd /src
tar --exclude=./.git --exclude=./.idea --exclude=./.bsp --exclude=./.bloop --exclude=./.metals --exclude='*/target' \
    --exclude=./target -cf - . | tar -xf - -C /work
cd /work

sbt --server -batch "$@"

mkdir -p /out
rm -rf /out/native-image /out/installer
[ -d target/native-image ] && cp -a target/native-image /out/native-image
[ -d target/installer ] && cp -a target/installer /out/installer
ls -la /out/native-image /out/installer 2>/dev/null || true
