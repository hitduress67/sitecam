# R8 keep rules (build.sh runs R8 from build-tools' d8.jar).
# Everything Android instantiates by name from the manifest, plus
# the JNI boundary, must keep its name and members; everything
# else may be shrunk, inlined and renamed.
#
# Adding a component? Add it here AND to AndroidManifest.xml
# (check_manifest.py already forces manifest/source agreement).
# Reflecting on SiteCam's own classes by name? check_manifest.py
# fails on Class.forName so this file gets reviewed first.

-keep class io.github.hitduress67.sitecam.*Activity { *; }
-keep class io.github.hitduress67.sitecam.UploadService { *; }
-keep class io.github.hitduress67.sitecam.ProofProvider { *; }

# JNI: Rust exports Java_io_github_hitduress67_sitecam_Native_*
# symbols; renaming the class or a native method breaks linking.
# <clinit> (System.loadLibrary) is kept with the class.
-keep class io.github.hitduress67.sitecam.Native {
    native <methods>;
}

# No -keepattributes SourceFile/LineNumberTable: javac -g:none
# already dropped debug tables from the shipped dex on purpose.
