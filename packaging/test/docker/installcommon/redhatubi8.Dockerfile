FROM redhat/ubi8:8.10-1796232539@sha256:27bbeae0316ffa318f3ec15ce24a199127d8d02bb208bb09f15f3fbba9bd6ed2

RUN yum -y update
# Grails 7: Java 17 required
RUN yum -y install java-17-openjdk java-17-openjdk-devel initscripts openssh openssl

COPY scripts/rd-util.sh /rd-util.sh
COPY scripts/rpm-tests.sh /init-tests.sh