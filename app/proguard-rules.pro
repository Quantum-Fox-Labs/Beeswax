# Bouncy Castle is 8 MB and the walkie-talkie uses one algorithm out of it. Everything it
# does not reach is dropped. Nothing else is touched: no renaming, no rewriting, and every
# class that is not Bouncy Castle's stays, so a stack trace still reads as the code does.
-dontobfuscate
-dontoptimize
-keepattributes *
-keep class !org.bouncycastle.**,** { *; }
