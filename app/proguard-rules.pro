# Release builds run R8 (app/build.gradle.kts).

# UniFFI's Kotlin bindings (uniffi.tasty_net, dev.tasty.android.core) call the Rust library
# through JNA. JNA binds the native functions to interface methods by name, reads Structure fields
# by reflection and calls callbacks through their interface, so the bindings and JNA are kept
# whole, names included.
-keep class com.sun.jna.** { *; }
-keep class * implements com.sun.jna.** { *; }
-keep class uniffi.** { *; }
-keep class dev.tasty.android.core.** { *; }
# The certificate check of the Hub client calls these classes through JNI, by name.
-keep,includedescriptorclasses class org.rustls.platformverifier.** { *; }
# JNA's desktop helpers refer to AWT, which Android does not have.
-dontwarn java.awt.**

# Keep class and method names so a crash report's stack trace reads without a mapping file.
-dontobfuscate
