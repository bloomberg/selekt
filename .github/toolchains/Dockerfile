ARG BASE_IMAGE=registry.access.redhat.com/ubi8/ubi@sha256:bd097b288df365aec7bad694c87036534ce94d1a4974c943f417f757f8eb2ac4
FROM ${BASE_IMAGE}

COPY install-system-packages.sh verify.sh /opt/selekt-toolchain/
RUN sh /opt/selekt-toolchain/install-system-packages.sh \
    && if command -v apk >/dev/null 2>&1; then \
         apk info -v | LC_ALL=C sort > /opt/selekt-toolchain/packages.txt; \
         sha256sum /var/cache/apk/APKINDEX.*.tar.gz > /opt/selekt-toolchain/repository-metadata.sha256; \
       else \
         rpm -qa --qf '%{NAME}-%{EPOCHNUM}:%{VERSION}-%{RELEASE}.%{ARCH}\n' \
           | LC_ALL=C sort > /opt/selekt-toolchain/packages.txt; \
         find /var/cache/dnf -path '*/repodata/repomd.xml' -exec sha256sum {} + \
           | LC_ALL=C sort > /opt/selekt-toolchain/repository-metadata.sha256; \
       fi \
    && sh /opt/selekt-toolchain/verify.sh

CMD ["/bin/sh"]
