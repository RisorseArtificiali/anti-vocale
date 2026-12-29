# Add project specific ProGuard rules here.

# MediaPipe
-keep class com.google.mediapipe.** { *; }
-dontwarn com.google.mediapipe.**

# Keep native methods
-keepclasseswithmembernames class * {
    native <methods>;
}

# TASK-883: the package-wide keep on com.antivocale.app.data.** was removed.
# Evidence from the R8 config analyzer + mapping (fdroidRelease): the rule kept
# 1007 classes unrenamed (355 of them compiler-generated inline lambdas), i.e.
# about half of every kept class in the build, while the package has ZERO
# reflective surfaces: no Parcelable/Serializable (no CREATOR contract), no
# Class.forName, no JNI string lookups (sherpa and LiteRT-LM look up only
# their own packages, kept below), and all serialization is compile-time
# kotlinx (its generated serializers are referenced statically and carry their
# own consumer rules). If a release-only NameNotFoundException ever traces
# back here, the 1.1.1 playbook applies: restore the keep for the named class
# only, never the package.

# Annotation processing classes (not needed at runtime)
-dontwarn javax.lang.model.**
-dontwarn autovalue.shaded.**
-dontwarn com.google.auto.value.**

# sherpa-onnx: Keep classes that native code accesses via reflection.
# TASK-883: this rule's keepclassmembers twin was removed; the R8 config
# analyzer proved it subsumed by this rule on both flavors.
-keep class com.k2fsa.sherpa.onnx.** { *; }
-dontwarn com.k2fsa.sherpa.onnx.**

# LiteRT-LM: Keep classes that native code accesses via reflection/JNI.
# TASK-883: the package-wide keepclassmembers and the two per-class member
# rules that lived here were removed; the R8 config analyzer proved all three
# subsumed by this section's class rule on both flavors (a keepclassmembers on
# the same pattern cannot keep anything the class rule does not already).
-keep class com.google.ai.edge.litertlm.** { *; }
-dontwarn com.google.ai.edge.litertlm.**

# Preserve Kotlin metadata for JNI reflection (sherpa-onnx native bridge)
-keepattributes *Annotation*, InnerClasses, Signature
-keepattributes Exceptions

# Keep transcription backend classes (registered dynamically via map)
-keep class com.antivocale.app.transcription.** { *; }

# TASK-1364: the silent-death telemetry carriers must stay DISTINCT classes.
# Crashlytics groups non-fatals by exception type, so the working/cached/unknown
# split only works if R8 full mode's horizontal class merging cannot fold these
# lookalike RuntimeException subclasses into one. The OOM-side carriers
# (OomBreadcrumbReport, MemoryProtectionRefusal) are already covered by the
# transcription keep above. Named classes only, never the package (TASK-883).
-keep class com.antivocale.app.util.NativeCrashDetector$SilentDeathWorkingProcess
-keep class com.antivocale.app.util.NativeCrashDetector$SilentDeathCachedIdleProcess
-keep class com.antivocale.app.util.NativeCrashDetector$SilentDeathUnknownLiveness

# sherpa's diarization JNI resolves the progress listener by
# GetMethodID("invoke", "(IIJ)Ljava/lang/Integer;"); only native code calls it,
# so it must survive any narrowing of the rule above (TASK-1060.5 device crash).
-keepclassmembers class com.antivocale.app.transcription.diarization.** implements kotlin.jvm.functions.Function3 {
    java.lang.Integer invoke(int, int, long);
}

# Keep WorkManager workers (instantiated by class name via WorkManager/Hilt at runtime,
# so R8's static tracer can't see them) — e.g. SubtitleChoiceTimeoutWorker (TASK-228.9)
-keep class com.antivocale.app.work.** { *; }

# Preserve @Keep annotations that native libraries rely on.
# TASK-883: the keepclassmembers-on-@Keep-members companion rule was removed;
# the R8 config analyzer showed it keeping zero items on both flavors, and the
# androidx.annotation consumer rules (present in the merged R8 config) already
# pin @Keep members, so the annotation's protection does not rest on this file.
-keep @androidx.annotation.Keep class * { *; }

# TASK-785: the Open Transcribe contract surface. The framework (and the
# client app across the binder) resolves each Parcelable's CREATOR
# reflectively, so the generated classes must survive R8 untouched.
-keep class org.opentranscribe.api.** { *; }
