# Release builds are shrunk (unused code and resources removed) but not renamed: the app is
# open source and sideloaded, so readable stack traces in logcat are worth more than the
# little that renaming would save.
-dontobfuscate
-keepattributes SourceFile,LineNumberTable

# commons-suncalc is annotated with SpotBugs annotations that aren't shipped with it.
-dontwarn edu.umd.cs.findbugs.annotations.**
