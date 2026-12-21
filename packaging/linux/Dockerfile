# The Linux build of JCommander (§13): native image, smoke test, DEB, RPM and tar.gz, on any machine with Docker.
#
#   docker build -t jcommander-linux-build packaging/linux
#   docker run --rm -v "<repository>:/src:ro" -v "<home>/.ivy2/local:/root/.ivy2/local:ro" \
#     -v jcommander-linux-cache:/root/.cache -v "<repository>/target/linux:/out" jcommander-linux-build
#
# Oracle Linux 9 keeps the executable on glibc 2.34: it runs on RHEL 9, Debian 12, Ubuntu 22.04 and newer.
# Native Image needs about 9 GB of memory for JCommander: give Docker at least 12 GB.
FROM container-registry.oracle.com/graalvm/native-image:25-ol9

# Libraries the statically linked JavaFX and AWT link against, git for the build, rpmbuild and dpkg-deb (EPEL) for
# the packages. libXxf86vm-devel is in the CodeReady Builder repository, which is off by default.
RUN microdnf install -y oracle-epel-release-el9 \
 && microdnf install -y --enablerepo=ol9_codeready_builder gtk3-devel libXtst-devel libXxf86vm-devel libXi-devel libXrender-devel mesa-libGL-devel \
      alsa-lib-devel freetype-devel fontconfig-devel git tar gzip findutils which rpm-build dpkg \
 && microdnf clean all

ARG SBT_VERSION=2.1.2
RUN curl -fsSL "https://github.com/sbt/sbt/releases/download/v${SBT_VERSION}/sbt-${SBT_VERSION}.tgz" | tar -xz -C /opt \
 && ln -s /opt/sbt/bin/sbt /usr/local/bin/sbt

# File names are UTF-8 in the build too; the image sets no locale.
ENV LC_ALL=C.UTF-8

COPY build.sh /usr/local/bin/jcommander-build
# The script may come from a Windows checkout with CRLF line endings.
RUN sed -i 's/\r$//' /usr/local/bin/jcommander-build && chmod +x /usr/local/bin/jcommander-build

ENTRYPOINT ["/usr/local/bin/jcommander-build"]
CMD ["installer"]
