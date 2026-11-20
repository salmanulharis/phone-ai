# Pinned versions

Versions were checked on 2026-11-20 against maven.google.com, Maven Central, GitHub releases and the official docs. Each was released at least two weeks earlier (before 2026-11-06), except where noted.

| Dependency | Version | Released | Notes |
|---|---|---|---|
| Android Gradle Plugin | 9.5.0 | – | built-in Kotlin |
| Kotlin | 2.4.21 | 2026-10-08 | on the root buildscript classpath, per the AGP 9 notes |
| KSP | 2.3.12 | 2026-09-09 | 2.3.13 is marked defective |
| Gradle | 9.8.2 | – | wrapper |
| Hilt / Dagger | 2.60.1 | 2026-07-06 | AGP 9 requires Dagger ≥ 2.59 |
| androidx.hilt | 1.4.0 | 2026-07-01 | needs compileSdk 37 |
| Compose BOM | 2026.09.00 | – | |
| navigation-compose | 2.10.2 | 2026-09-23 | needs compileSdk 37 |
| Room | 2.8.5 | 2026-09-09 | |
| androidx.sqlite | 2.7.1 | 2026-09-09 | required by SQLCipher |
| SQLCipher (net.zetetic:sqlcipher-android) | 4.20.0 | 2026-10-27 | `SupportOpenHelperFactory` |
| DataStore | 1.3.0 | 2026-10-21 | |
| WorkManager | 2.12.0 | 2026-09-23 | |
| OkHttp / mockwebserver3 | 5.5.1 | 2026-10-22 | |
| kotlinx.serialization | 1.12.0 | 2026-10-19 | |
| kotlinx.coroutines | 1.10.2 | – | |
| LiteRT-LM (`com.google.ai.edge.litertlm:litertlm-android`) | 0.19.1 | 2026-11-05 | 15 days old at build time |
| llama.cpp | b12138 | 2026-11-05 | source tarball SHA-256 `a766c9ae…bddfe2`, fetched by CMake |
| NDK / CMake | 29.0.14206865 / 3.22.1 | – | from the installed SDK |
| material-icons-extended | 1.7.8 | 2025-02-12 | artifact frozen upstream |
