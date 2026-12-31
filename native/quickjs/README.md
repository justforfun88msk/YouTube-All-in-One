# 2.27.1 Android compatibility diagnostic (offline)

Uses the official MIT-licensed QuickJS 2026-06-04 core (https://bellard.org/quickjs/quickjs-2026-06-04.tar.xz), included unmodified as an archive and verified by SHA-256. No quickjs-libc, file, network, browser, or arbitrary script input is exposed by the diagnostic JNI bridge. The five fixed tests check JavaScript language features, JSON, memory cap, timeout, and absence of host APIs. Each test has a separate runtime/context, limited memory and stack, and a monotonic interrupt deadline.

Build on Linux: set ANDROID_NDK_HOME to an Android NDK r27d installation, run ./build.sh. This produces the diagnostic shared library for arm64-v8a, armeabi-v7a and x86_64, Android API 26 minimum. The included binaries are the corresponding outputs. The application UI calls the fixed checks only on explicit request from Settings using a background coroutine. The system WebView provider version is displayed separately. This diagnostic is not a media stream evaluator and does not change any media address transformations, authentication, or access decisions.

Run ./test-host.sh to execute a host-native check using a C toolchain. Both Android device execution and the original full developer release build still require the project environment and original native VPN binaries/signing configuration. No developer modules were substituted.

Run ./test-jni-host.sh with JAVA_HOME set to a Linux JDK to check both successful JNI execution and the missing-library path.
