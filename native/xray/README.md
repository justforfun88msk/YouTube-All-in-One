# Xray/VLESS native module for 2.28g
The existing Android app expects the executable `libxray.so` in its nativeLibraryDir and launches it as `run -c <config>`. Both ABI variants now contain Xray 26.11.9, commit 676eaf66f8f05d4d558ee7a74b4736623d3feeb9.
 
* arm64-v8a: unchanged official Android asset, Xray-android-arm64-v8a.zip, SHA256 edcefc25b9b3195b11e18624c8269a969d6aabc39c6298a9a5ab29de15d46f3b, https://github.com/XTLS/Xray-core/releases/tag/v26.11.9.
* armeabi-v7a: built from the same commit, source archive supplied here (MPL-2.0), Go 1.27.5, Android NDK r27d, min API 26, with 16 KiB ELF alignment. The upstream release does not provide an Android ARMv7 asset.
* The official Linux executable from the same release was used for local testing, SHA256 of the release zip b651f7e1d9966ee2c1b1ee1bf8b52c72771824d3065dce96bbc8bcc19ed95f82, matched to upstream .dgst.
* Local integration test: 8 configuration variants accepted, 4 real traffic checks HTTP/CONNECT/SOCKS5 TCP/UDP passed. The fixture exclusively uses local synthetic server and ports; the test server's outbound rules only permit the two test endpoints. No external VPN or media services were accessed. Actual Android-device execution is not yet verified.
* All three expected native executables/libraries (libawg.so, libxray.so, libhev-socks5-tunnel.so) are in each corresponding APK, which are signed again for debug testing. DEX, resources and manifest remain unchanged from the 2.28g build. The new APK signature is not compatible with an earlier production or debug install signed with a different key.
