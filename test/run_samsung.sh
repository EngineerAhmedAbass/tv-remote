#!/usr/bin/env sh
# تجربة التحكم في سامسونج ضد تليفزيون وهمي.
# الاستخدام: test/run_samsung.sh <org.json jar> <workdir> [--reject] [--no-upnp]
# (محتاج: pip install websockets cryptography، و json.jar من Maven: org.json:json)
JSONJAR="$1"; W="$2"; shift 2; R="$(cd "$(dirname "$0")/.." && pwd)"
rm -rf "$W"; mkdir -p "$W/classes"
J="$R/android/app/src/main/java/com/tvremote/app"
javac -encoding UTF-8 -cp "$JSONJAR" -d "$W/classes" "$J/Proto.java" "$J/TvClient.java" "$J/Remote.java" "$J/L.java" "$J/TlsTrust.java" "$J/Ws.java" "$J/LgClient.java" "$J/SamsungClient.java" "$R/test/SamsungTest.java" 2>&1 | grep -v _OPTIONS
python3 -I "$R/test/fake_samsung.py" "$W" "$@" & PID=$!
i=0; while ! grep -q ready "$W/sam.log" 2>/dev/null; do i=$((i+1)); [ $i -gt 100 ] && break; sleep 0.1; done
timeout 60 java -cp "$W/classes:$JSONJAR" com.tvremote.app.SamsungTest 2>&1 | grep -v _OPTIONS
echo "exit $?"
sleep 0.5; kill $PID
echo "--- TV log"; cat "$W/sam.log"
