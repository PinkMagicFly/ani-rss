#!/bin/sh
set -eu
export LANG=C.UTF-8 LC_ALL=C.UTF-8
jar=/usr/app/ani-rss.jar
if [ ! -s "$jar" ]; then
    echo "缺少镜像内置的 $jar" >&2
    exit 1
fi

# /api/stop uses exit 0 to request a restart. Forward container stops to this JVM only.
pid=
trap 'if [ -n "$pid" ]; then kill -TERM "$pid" 2>/dev/null || :; wait "$pid" || :; fi; exit 0' TERM INT
while :; do
    java -Xms60m -Xmx1g -Xss256k \
      -XX:+IgnoreUnrecognizedVMOptions \
      -Dfile.encoding=UTF-8 \
      -Xgcpolicy:gencon -Xshareclasses:none \
      -Xquickstart -Xcompressedrefs -Xtune:virtualized \
      -XX:+UseStringDeduplication -XX:-ShrinkHeapInSteps \
      -XX:TieredStopAtLevel=1 -XX:+UseCompactObjectHeaders \
      --enable-native-access=ALL-UNNAMED \
      --add-opens=java.base/java.net=ALL-UNNAMED \
      --add-opens=java.base/sun.net.www.protocol.https=ALL-UNNAMED \
      -jar "$jar" &
    pid=$!
    wait "$pid" || exit $?
    pid=
done
