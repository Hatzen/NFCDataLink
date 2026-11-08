# Consumer ProGuard / R8 rules for :nfc-datalink library module
-keep class de.hartz.software.nfcdatalink.core.** { *; }
-keep interface de.hartz.software.nfcdatalink.core.** { *; }
-keep enum de.hartz.software.nfcdatalink.core.** { *; }
-keepnames class * extends android.nfc.cardemulation.HostApduService

