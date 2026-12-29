# On-device Noise smoke test

`OnDeviceNoiseSmoke.java` proves the Noise layer runs **on the target device**,
not just on the host JVM.

This exists because a host-only suite certified a JCA implementation that could
not run at all: on the Bravia (API 31), `KeyFactory "X25519"` throws
`NoSuchAlgorithmException` and `java.security.spec.XECPrivateKeySpec` does not
exist (both arrive at API 33). The unit tests passed on OpenJDK 17 and told us
nothing about the device.

Run it against any Android target:

    gradle jar                                    # build the core jar
    d8 --lib $ANDROID_HOME/platforms/android-35/android.jar \
       --output . core.jar bcprov-jdk18on-*.jar kotlin-stdlib-*.jar OnDeviceNoiseSmoke.class
    adb push classes.dex /data/local/tmp/
    adb shell 'cd /data/local/tmp && CLASSPATH=classes.dex app_process /system/bin NoiseSmoke'

Expected output ends with `SMOKE_RESULT=PASS`.

Last verified 2026-11-26 on `192.168.1.20` (Sony XR-65A80CJ, MT5895, API 31,
armeabi-v7a): handshake hashes agree, transport round-trips.
