FROM redhat/ubi8:8.10-1795422943@sha256:432e88be04b5561187a01fe33429cd2ce7a8408a00f000d8136df368dcab306f

RUN yum -y update
# Grails 7: Java 17 required
RUN yum -y install java-17-openjdk java-17-openjdk-devel initscripts openssh openssl

COPY scripts/rd-util.sh /rd-util.sh
COPY scripts/rpm-tests.sh /init-tests.sh