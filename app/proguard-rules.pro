# Entry point run by app_process with shell identity (see Privileged.setInternalDisplayPower).
-keep class io.github.beeaann.dockos.privileged.DisplayPowerMain { public static void main(java.lang.String[]); }
-keep class io.github.beeaann.dockos.privileged.DisplayPower { *; }

# ADB client stack: TLS provider and crypto are loaded reflectively.
-keep class org.conscrypt.** { *; }
-keep class io.github.muntashirakon.** { *; }
-keep class org.bouncycastle.** { *; }
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn javax.naming.**
