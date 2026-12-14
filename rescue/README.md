# BleedSeed Rescue

A tiny adb client that connects to this phone's own Wireless debugging and switches
BleedSeed's launcher icon back on (`run-as com.sloplvi.bleedseed pm enable ...LauncherAlias`),
or opens BleedSeed's setup screen.

**Keep the signing key** (`keystore/rescue.jks`, not in git). To build, add it plus `keystore/keystore.properties`
with `storePassword=…`, `keyAlias=rescue`, `keyPassword=…`.
Updates to this app only install over the old one if they're signed with this file.

Build: `gradle assembleRelease` with the Android SDK (platform 36).

Uses LibADB Android (Apache-2.0 option of its dual licence) and SPAKE2-Java (LGPL-3.0),
copied into app/src/main/java; their licences are in `licenses/`.
