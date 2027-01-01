plugins {
    alias(libs.plugins.android.application)
    // TASK-710: org.jetbrains.kotlin.android is REMOVED under AGP 9's
    // built-in Kotlin (applying it is a hard configuration error). The
    // compose compiler plugin stays: built-in Kotlin still runs it.
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
}

import java.util.Properties
import java.io.FileInputStream

// Load keystore properties
val keystorePropertiesFile = rootProject.file("keystore.properties")
val keystoreProperties = Properties()
if (keystorePropertiesFile.exists()) {
    keystoreProperties.load(FileInputStream(keystorePropertiesFile))
}

// The base application id, single-sourced for the OAuth redirect scheme
// placeholders (review 2026-10-15): defaultConfig and the suffixed build
// types all derive from this one literal.
val APP_ID_BASE = "com.antivocale.app"

android {
    namespace = "com.antivocale.app"
    compileSdk = 36

    // Pinned to the NDK the fdroiddata builds actually resolve to: r27
    // (27.0.12077973), the toolchain behind the strip/compile bytes we
    // must match reproducibly. AGP strips the packaged .so with the NDK's
    // llvm-strip; an unpinned (or absent) NDK made release APKs differ
    // from the F-Droid buildserver byte-for-byte (fdroiddata MR !46215).
    // TASK-710 note: AGP 9's DEFAULT NDK is 28.2.13676358, so this pin is
    // now the ONLY thing holding r27 - never read "AGP default" into it.
    // Keep in sync with the recipe.
    ndkVersion = "27.0.12077973"

    // TASK-853: the JNI bridge over the Cactus Needle speech engine
    // (libneedle.a, fetched by scripts/fetch-whistle-engine.sh into
    // app/libs/whistle/<abi>/). Upstream ships no android-x86_64 build, so
    // the x86_64 APK carries a STUB whistle_jni whose every call fails;
    // WhistleNative.available only means the bridge linked, and callers
    // gate on load()/isSpeechLoaded() (false on the stub). Missing arm
    // libs (fresh clone without the fetch script) fail the build loudly
    // here rather than at first use - run the script after cloning.
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    // ONE read of the property feeds both consumers (the CMake stub
    // switch below and the BuildConfig mirror in defaultConfig): the
    // name literal exists exactly once, the catalogIndexVersion pattern.
    // PRESENCE-keyed by design (the F-Droid recipe passes it bare):
    // -PwhistleEngineDisabled=false does NOT re-enable the engine.
    val whistleEngineDisabled = project.hasProperty("whistleEngineDisabled")

    // TASK-854: -PwhistleEngineDisabled (the F-Droid recipe sets it) makes
    // every ABI build the stub bridge: the needle engine ships only as a
    // prebuilt .a with no buildable source upstream, which F-Droid's
    // native-binary policy rejects. Play/nightly builds leave it unset.
    if (whistleEngineDisabled) {
        defaultConfig {
            externalNativeBuild {
                cmake {
                    arguments += "-DWHISTLE_ENGINE_DISABLED=ON"
                }
            }
        }
    }

    defaultConfig {
        applicationId = "com.antivocale.app"
        minSdk = 26
        targetSdk = 36
        versionCode = 59
        versionName = "1.19.3-SNAPSHOT"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables {
            useSupportLibrary = true
        }

        // AppAuth redirect scheme for HuggingFace OAuth: DERIVED from the
        // applicationId expression (review 2026-10-15: four hand-kept
        // literals could drift; redirectUri() must match the placeholder).
        // The buildType suffixes below append to the same literal.
        manifestPlaceholders["appAuthRedirectScheme"] = APP_ID_BASE

        // TASK-643: version-scoped catalog index. Keyed by versionName
        // (flavor/ABI-independent; versionCode derives per-ABI on F-Droid),
        // SNAPSHOT stripped so dev builds point at the not-yet-published
        // release index and fall back to the bundled asset: an entry cannot
        // reach installed apps earlier than the release that supports it.
        val catalogIndexVersion = versionName.toString().removeSuffix("-SNAPSHOT")
        buildConfigField(
            "String",
            "CATALOG_INDEX_URL",
            "\"https://raw.githubusercontent.com/RisorseArtificiali/anti-vocale/main/app/src/main/assets/external-catalog/index-$catalogIndexVersion.json\""
        )
        // The bundled asset name, emitted from the SAME version variable so the
        // URL layout and the asset path cannot drift apart (no string surgery).
        buildConfigField(
            "String",
            "CATALOG_INDEX_ASSET",
            "\"external-catalog/index-$catalogIndexVersion.json\""
        )

        // TASK-865/C (the F-Droid UX gate): mirrors the SAME
        // whistleEngineDisabled property that stubs the native bridge, so a
        // stub build also hides the Whistle catalog card instead of letting
        // users download 17 MB of weights for an engine that cannot load.
        // One gradle property, two consumers (CMake + BuildConfig): they
        // cannot drift apart because both read this exact name.
        buildConfigField(
            "boolean",
            "WHISTLE_ENGINE_DISABLED",
            if (whistleEngineDisabled) "true" else "false"
        )

        // Speculative-decoding (MTP) "model update available" prompt gate.
        // Off until the LiteRT-LM runtime can actually engage the Gemma MTP drafter
        // (TASK-221 bumps litertlm-android to 0.13.1+ and flips this to true). The
        // version-stamp plumbing in ModelDownloader ships now (TASK-236); this flag
        // only controls whether the re-download prompt is surfaced to users.
        buildConfigField("boolean", "MTP_SPECULATIVE_DECODING_ENABLED", "false")
    }

    signingConfigs {
        create("release") {
            if (keystoreProperties["storeFile"] != null) {
                storeFile = file(keystoreProperties["storeFile"] as String)
                storePassword = keystoreProperties["storePassword"] as String
                keyAlias = keystoreProperties["keyAlias"] as String
                keyPassword = keystoreProperties["keyPassword"] as String
            }
        }
    }

    flavorDimensions += "store"
    productFlavors {
        create("playStore") {
            dimension = "store"
        }
        create("fdroid") {
            dimension = "store"
        }
    }

    buildTypes {
        release {
            // Only apply the release signing config when keystore.properties exists
            // (Play Store CI). Without it, the APK is unsigned — correct for F-Droid.
            if (keystoreProperties["storeFile"] != null) {
                signingConfig = signingConfigs.getByName("release")
            }
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            isMinifyEnabled = false
            // Suffix the applicationId so a debug APK installs ALONGSIDE the release /
            // Play Store build (different package) instead of conflicting on signature.
            applicationIdSuffix = ".debug"
            // Own OAuth redirect scheme (TASK-838 review F1): two installed
            // builds sharing one scheme fight over the implicit redirect;
            // HuggingFaceOAuthConfig.redirectUri() derives from applicationId,
            // and this placeholder feeds the AppAuth library's redirect
            // activity to match. Needs the URI registered on the HF OAuth app.
            manifestPlaceholders["appAuthRedirectScheme"] = APP_ID_BASE + applicationIdSuffix
        }
        // GH #159: the nightly build type, cloned from release so the nightly
        // APK is a true release artifact (R8, resource shrink) but carries its
        // OWN applicationId and label: it installs side-by-side with the
        // store build instead of replacing it, and the launcher says which
        // is which. initWith copies the release block's conditional signing
        // assignment only if keystore.properties existed when that block ran;
        // re-assert it explicitly so the nightly never depends on block order.
        create("nightly") {
            initWith(getByName("release"))
            applicationIdSuffix = ".nightly"
            // Own OAuth redirect scheme, same rationale as the debug block.
            manifestPlaceholders["appAuthRedirectScheme"] = APP_ID_BASE + applicationIdSuffix
            if (keystoreProperties["storeFile"] != null) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    // Per-ABI APK splits: produces separate APKs for each architecture instead of one
    // 259MB universal APK. Each ABI gets a distinct versionCode so F-Droid can serve
    // the correct one per device.
    //
    // DISABLED for bundle (AAB) builds: an App Bundle already embeds all ABIs and
    // Google Play performs the split server-side, so splits.abi is redundant there
    // and makes the bundle task fail ("Sequence contains more than one matching
    // element" in build<Variant>PreBundle). Keeping it for assemble* preserves the
    // per-ABI APK output F-Droid relies on, byte-for-byte.
    val buildingBundle = gradle.startParameter.taskNames.any { it.contains("bundle", true) }
    splits {
        abi {
            isEnable = !buildingBundle
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86_64")
            isUniversalApk = false
        }
    }

    // Map ABI to versionCode suffix: base * 10 + arch (1=armeabi-v7a, 2=arm64-v8a, 4=x86_64)
    androidComponents.onVariants { variant ->
        variant.outputs.forEach { output ->
            val abi = output.filters.find { it.filterType == com.android.build.api.variant.FilterConfiguration.FilterType.ABI }
            val abiCode = when (abi?.identifier) {
                "armeabi-v7a" -> 1
                "arm64-v8a" -> 2
                "x86_64" -> 4
                else -> 0
            }
            if (abiCode > 0) {
                // No ?: N fallback: the literal sat at 44 from the v1.13.0 bump while the base reached 46 (TASK-683.2).
                val baseVersionCode = requireNotNull(defaultConfig.versionCode) {
                    "Per-ABI versionCode derivation needs defaultConfig.versionCode set"
                }
                (output as com.android.build.api.variant.impl.VariantOutputImpl).versionCode
                    .set(baseVersionCode * 10 + abiCode)
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    buildFeatures {
        compose = true
        buildConfig = true
        // AGP 9 ships AIDL off by default; the Open Transcribe contract
        // (TASK-785) is the first AIDL surface in the app.
        aidl = true
    }

    androidResources {
        // The AAB carries every LIBRARY locale (AndroidX and friends ship
        // dozens, values-te among them); Play's translation validation
        // started rejecting bundles with languages it cannot translate
        // (v1.16.0's first publish: "languages are not supported for
        // translation: te"). The filter is DERIVED from the res tree, so a
        // new values-XX locale rides along automatically instead of rotting
        // as a third hand-maintained list beside the picker and
        // locales_config.xml; the assert keeps a non-locale values-* folder
        // (a future values-night) from poisoning the list with a build
        // error instead of a silent strip. Base-language LIBRARY resources
        // of listed entries still ride along (generic pt beside pt-rBR):
        // the strip drops languages ABSENT from the list, and every
        // survivor is a language Play can translate. Deliberately
        // module-wide, so the F-Droid APK and nightly match: library
        // locales outside the app's own picker were never a feature.
        val resLocales = file("src/main/res")
            .listFiles { f -> f.isDirectory && f.name.startsWith("values-") }
            .orEmpty()
            .map { it.name.removePrefix("values-") }
            .filter { it.isNotBlank() }
        require(resLocales.all { Regex("[a-z]{2}(-r[A-Z]{2})?").matches(it) }) {
            "non-locale values-* folder in src/main/res would poison localeFilters: $resLocales"
        }
        localeFilters += resLocales + "en"
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    lint {
        // TASK-251: errors are fatal (the CI gate); the 250 pre-existing warnings
        // are pinned in lint-baseline.xml and reviewed at release time. New
        // warnings surface (not baseline-hidden) only if their file+line changes.
        baseline = file("lint-baseline.xml")
        abortOnError = true
        warningsAsErrors = false
    }

    testOptions {
        unitTests {
            isReturnDefaultValues = true
            isIncludeAndroidResources = true
            all { test ->
                // TASK-960 incident #4 (2026-11-09, run 42550173620): with
                // no maxHeapSize set, AGP leaves the fork ceiling to the
                // JVM default (physical RAM / 4: ~4g on the 16g CI
                // runner), and the single test fork died on CI with an
                // observed instrument-time OutOfMemoryError ("can't
                // create byte array" at JPLISAgent.c:844) cascading
                // through every remaining class for 45 minutes while the
                // same suite ran green on roomier hosts. WORKING
                // HYPOTHESIS (no heap dump survived): per-classloader
                // Robolectric accumulation in one fork (the suite runs
                // four SDK configs: ~242 default-36, 52x sdk=34, 15x
                // sdk=31, 1x sdk=28). The containment, valid under any
                // accumulation reading: periodic forking. forkEvery counts
                // TEST CLASSES (the suite runs ~311 per flavor), so 100
                // replaces the fork 3-4 times per run and releases the
                // accumulated classspaces for a few JVM cold starts. Do
                // NOT cap maxHeapSize here instead: any fixed cap below
                // the runner's own RAM-derived ceiling just moves the OOM
                // earlier. The deeper fix (unifying the SDK pins so fewer
                // classspaces exist at all) is tracked in its own task.
                // 2026-12-06 (CI 47618643522, twice-reproduced): the
                // TranscriptTextStoreTest fat-row fixtures (the 2MB-window
                // wall tests ride multi-MB strings) raised the per-fork
                // floor enough that a diarization fixture OOMed, a flow
                // test timed out, and mockk's ByteBuddy attach failed in
                // the same fork region on the CI runner. Halving the fork
                // period halves the accumulation AND moves every boundary
                // off the compositions that broke.
                // 2026-12-07 (local full-suite runs, twice-reproduced): the
                // TASK-1058/1077 fixture additions raised the per-fork floor
                // again (an OOM cascade through SegmentedResumeTest and five
                // TranscriptionSessionResumeTest neighbors in one fork, the
                // same signature as the 2026-12-06 incident above, green when
                // the class runs alone). Same remedy as the precedent:
                // halve the period, move every composition boundary.
                // 2026-12-23 (local full-suite runs, twice-reproduced): the
                // TASK-1230 fixture additions (six tests, two of them full
                // 60-chunk session-engage runs in TranscriptionSessionResumeTest)
                // shifted the compositions again: ShareShortcutIconsTest, a
                // NATIVE-graphics Robolectric class, died on ColorSpace static
                // init in its fork (ExceptionInInitializerError then
                // NoClassDefFoundError), green solo and green under the
                // production-only diff, red only with the fixture additions
                // (the fourth instance of this signature). Same remedy:
                // halve the period (25 -> 13, the ceil half), move every
                // composition boundary.
                test.forkEvery = 13
                // mockk's ByteBuddy agent must self-attach to the test JVM.
                // Without this flag the self-attach is refused and the
                // external-process fallback fails too, but ONLY when a
                // Robolectric suite initialized earlier in the same fork
                // (proven 2026-12-05: LogsViewModelRowCacheTest green solo,
                // deterministically red after TranscriptTextStoreTest in
                // one invocation; the fork reshuffle in TASK-960 made the
                // composition reachable, macOS refused the fallback attach).
                // Documented remedy for this exact ByteBuddy error.
                test.jvmArgs("-Djdk.attach.allowAttachSelf=true")
                // The startup-agent cure (see the mockk-agent-jvm dep): the
                // flag above keeps self-attach legal; this makes it moot by
                // pre-loading the agent, immune to the Robolectric sandbox.
                test.jvmArgs("-javaagent:$mockkAgentJar")
            }
        }
    }
}

// Disable AGP's ArtProfile task. It generates assets/dexopt/baseline.prof and
// baseline.profm from the dex with non-deterministic content (per-build ordering
// variation), which breaks byte-for-byte reproducibility: F-Droid's rebuild and
// our reference differ in these files, so the signature integrity check fails
// after apksigcopier copies our signature onto F-Droid's APK. Documented by
// F-Droid as "Bug: baseline.prof not deterministic" in the Reproducible Builds
// guide. Disabling drops both profile files from the APK; baseline profiles are
// a runtime optimization only, not functional.
//
// Use whenTaskAdded (not afterEvaluate): ArtProfile tasks are created lazily
// AFTER project evaluation, so afterEvaluate matches zero tasks (verified by
// probe). whenTaskAdded fires as each task is created and catches all of them.
tasks.whenTaskAdded {
    if (name.contains("ArtProfile")) {
        enabled = false
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
    }
}

// TASK-1193 (LiteRT-LM 0.21.0): the 0.21.0 AAR ships Java 25 bytecode
// (class major 69), which a JDK 21 javac refuses to read on the classpath
// ("bad class file ... class file has wrong version 69.0"). The bytecode
// TARGETS stay 21 everywhere (compileOptions + jvmTarget above): what
// moves to a JDK 25 Gradle toolchain launcher is only the JVM that READS
// the AAR classes, i.e. the unit-test run and the unit-test compile tasks
// that put the AAR on their classpath. The maintainer's JAVA_HOME
// sdkman-21 flow stays untouched for everything else: the Gradle daemon,
// the main compile, D8 and the release assembles never see a second
// JAVA_HOME. The launcher resolves by toolchain detection (SDKMAN), never
// from PATH java, so the wrapper-breaking PATH-25 is irrelevant here.
// ONE shared toolchain spec decision: the Test tasks take the launcher,
// the unit-test javac takes the compiler from the same JDK 25 spec.
// (JavaCompile has no javaLauncher, only javaCompiler, so this is two
// lookups of one version, not one: proven 2026-12-24 when collapsing them
// to a single launcherFor broke the script build.)
// SCOPE NOTE: the unit-test KOTLIN compile tasks (compile<Variant>UnitTestKotlin)
// are deliberately NOT wired: the spike proved the Kotlin 2.4.10 compiler
// running on the JDK 21 daemon reads the class-69 AAR fine. If a future
// Kotlin or AAR bump breaks that, the failure is loud at test-compile
// time, not silent; wire them then, do not speculate now.
//
// TASK-1413: the providers above are NOT lazy where it matters. AGP 9
// (source verified on 9.4.1 and 9.5.1, JavaCompileUtils.configureProperties)
// reads task.javaCompiler.orNull while CONFIGURING every unit-test
// JavaCompile task, for every variant, during project configuration: the
// compiler feeds the jdk-image transform behind the --system argument
// under Java 9+ source compatibility. So any provider wired into
// javaCompiler is resolved during EVERY build's configuration, and a
// machine without JDK 25 (the F-Droid buildserver image) failed even
// assembleFdroidRelease with "Cannot find a Java installation matching
// languageVersion=25". The wiring is now gated on a one-shot probe: when
// JDK 25 is visible the wiring is exactly as before; when it is not,
// nothing toolchain-shaped is wired (configuration and release assembles
// pass on JDK 21 alone) and running the tests fails loudly on the missing
// JDK instead of silently degrading to JDK 21. The probe cannot download
// anything: this build configures no toolchain resolver plugin, so Gradle
// auto-provisioning is impossible here by construction.
// Single sources for the shared literals below (file convention, like
// APP_ID_BASE): the JDK version feeds both toolchain specs, the name
// fragment matches the javac tasks in both branches.
val jdk25LanguageVersion = JavaLanguageVersion.of(25)
val unitTestJavacNameFragment = "UnitTestJavaWithJavac"
val jdk25Toolchain = javaToolchains.launcherFor {
    languageVersion.set(jdk25LanguageVersion)
}
// The probe resolves the COMPILER, not the launcher: compilerFor is the
// resource AGP reads at configuration time, and it demands a full JDK (a
// JRE 25 satisfies the launcher alone, so probing the launcher would let
// a JRE-only machine pass and re-arm the configure-time failure).
val jdk25Compiler = javaToolchains.compilerFor {
    languageVersion.set(jdk25LanguageVersion)
}
val jdk25Available = try {
    jdk25Compiler.get()
    true
} catch (probeFailure: Exception) {
    // The miss surfaces as internal Gradle provider/toolchain exception
    // types (PropertyQueryException / ToolchainProvisioningException),
    // so catching the stable boundary is the only version-proof probe.
    // The cause text is logged, not just the miss verdict: a future
    // resolver plugin failing to download is not the same as no JDK.
    logger.warn(
        "No usable JDK 25 installation is visible to Gradle toolchain " +
            "detection: unit tests cannot run on this machine until one is " +
            "installed (TASK-1193/1413). Release assembles are unaffected. " +
            "Probe failure: ${probeFailure.message}"
    )
    false
}
if (jdk25Available) {
    tasks.withType<Test>().configureEach {
        javaLauncher.set(jdk25Toolchain)
    }
    tasks.withType<JavaCompile>().configureEach {
        // Only the unit-test javac reads the AAR; the main JavaCompile keeps
        // the daemon JDK 21. The unit-test javac task names all contain
        // "UnitTestJavaWithJavac" (AGP: compile<Variant>UnitTestJavaWithJavac).
        // AndroidTest javac tasks are deliberately unwired too: their
        // sources reference no LiteRT classes today, so daemon javac 21
        // never loads the class-69 AAR; if that ever changes the failure
        // is loud at android-test compile time, same as the Kotlin note
        // above.
        if (name.contains(unitTestJavacNameFragment)) {
            javaCompiler.set(jdk25Compiler)
        }
    }
} else {
    // Loud, named failure for test runs on machines without JDK 25: the
    // guard fires before any JDK 21 javac can trip over the class-69 AAR
    // with a message that would point at the wrong cause. Test tasks are
    // guarded too so a from-cache unit-test compile cannot slide the run
    // onto a silent JDK 21 launcher.
    val missingJdk25Message =
        "This task needs the JDK 25 Gradle toolchain, which is not visible " +
            "on this machine. The unit tests read the LiteRT-LM 0.21.0 AAR, " +
            "whose classes are Java 25 bytecode (class file version 69) that " +
            "a JDK 21 compiler cannot parse. Install a JDK 25 so Gradle " +
            "toolchain detection finds it, then rerun. Release assembles do " +
            "not need JDK 25."
    tasks.withType<JavaCompile>().configureEach {
        if (name.contains(unitTestJavacNameFragment)) {
            doFirst { throw GradleException(missingJdk25Message) }
        }
    }
    tasks.withType<Test>().configureEach {
        doFirst { throw GradleException(missingJdk25Message) }
    }
}

// TASK-387: Byteman race-injection profile. Resolved but NOT on any classpath:
// the agent jar is only referenced as a -javaagent path when -Pbyteman is set,
// so the standard suite stays byte-identical (guide: byteman-guide-for-agents).
val bytemanAgent = configurations.create("bytemanAgent")

// The mockk-agent jar, resolved ONCE at configuration time for the
// -javaagent test-JVM argument (see the mockk-agent-jvm test dependency
// comment inside dependencies for why the agent must load at startup).
val mockkAgentJar = configurations.detachedConfiguration(
    dependencies.create("io.mockk:mockk-agent-jvm:${libs.versions.mockk.get()}")
).resolve().first { it.name.startsWith("byte-buddy-agent-") }

dependencies {
    "bytemanAgent"("org.jboss.byteman:byteman:4.0.27")

    // Firebase Crashlytics only — playStore flavor (F-Droid build is Firebase-free).
    // firebase-analytics deliberately omitted: it transitively pulls play-services-measurement
    // + ads-adservices, which inject AD_ID / ACCESS_ADSERVICES_* permissions that contradict the
    // app's "no tracking, no ads" promise. Crashlytics needs none of those. Install/country stats
    // come from the Play Console, not Firebase, so Analytics is unused here.
    "playStoreImplementation"(platform(libs.firebase.bom))
    "playStoreImplementation"(libs.firebase.crashlytics)

    // LiteRT-LM for multimodal inference (text + audio). v0.13.1 adds MTP speculative-
    // decoding runtime support (TASK-221); pairs with the version-stamp prompt in TASK-236.
    // https://maven.google.com/web/index.html#com.google.ai.edge.litertlm:litertlm-android
    implementation(libs.litertlm)

    // MediaPipe GenAI - kept as fallback for text-only inference
    implementation(libs.mediapipe.genai)

    // Jetpack Compose BOM
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.icons.extended)

    // TASK-491: coach-mark overlays for the first-install welcome tour.
    // v3.2.x pulls jetbrains-compose 1.8.1 transitively: with the BOM BELOW
    // that line, compile and runtime resolved DIFFERENT foundation versions
    // and FlowRow's experimental-signature break crashed the icon page
    // (TASK-753). The BOM now sits above it (2025.06.01 -> foundation 1.8.3,
    // both classpaths converge). The split CAN return via any dependency
    // pulling jetbrains-compose above the BOM: scripts/check-compose-parity.sh
    // guards it (run it in the release preflight and after any toml edit).
    implementation(libs.reveal.core)

    // AndroidX Core
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)

    // Material Components (for XML Material3 theme)
    implementation(libs.material)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.exifinterface)

    // Coroutines
    implementation(libs.coroutines.android)

    // DataStore for preferences
    implementation(libs.androidx.datastore.preferences)

    // OkHttp for model downloads
    implementation(libs.okhttp)

    // Security for encrypted shared preferences
    implementation(libs.androidx.security.crypto)

    // AppAuth for OAuth authentication (HuggingFace)
    implementation(libs.appauth)

    // sherpa-onnx v2.0.4 for ONNX-based ASR (Parakeet TDT, Whisper, Qwen3-ASR, Nemotron).
    // v2.0.0 (TASK-668): JNI C++ exceptions in recognizer/punctuation
    // constructors now surface as Java exceptions (our #3988; re-audit the
    // TranscriptionException flow), whisper byte-level-BPE character-loss fix
    // (#3965, ours), Canary lang2id-from-vocab + warn (#3962, ours), moonshine
    // v2 decoder mask fix (ours), VAD int64 positions (long-stream SIGSEGV,
    // #4079), NeMo mel log-zero guard (#3999), omnilingual short-input abort
    // (#4043), JNI BMP strings (#4064), espeak-ng/piper-phonemize removed
    // (#4055; AAR contents change).
    // SRCLIB PIN: k2-fsa/sherpa-onnx v2.0.4 = commit 4d40f91e0ddedf4bc7937aee5a2ca5862785a745
    // (for the F-Droid recipe; keep in sync with scripts/fetch-sherpa-aar.sh).
    // Stock prebuilt AAR (all 4 ABIs).
    implementation(files("libs/sherpa-onnx.aar"))

    // Apache Commons Compress for tar.bz2 extraction
    implementation(libs.commons.compress)

    // Hilt dependency injection
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    implementation(libs.androidx.hilt.navigation.compose)

    // WorkManager + hilt-work: powers the subtitle-choice timeout worker (Task 9).
    // hilt-work pinned to 1.2.0 to match androidx.hilt:hilt-navigation-compose above.
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.androidx.hilt.work)
    ksp(libs.androidx.hilt.compiler)

    // Room database for log persistence
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    // Debug
    debugImplementation(libs.compose.ui.tooling)
    debugImplementation(libs.compose.ui.test.manifest)

    // Testing
    testImplementation(libs.junit)
    testImplementation(libs.org.json)
    testImplementation(libs.mockk)
    // CI 47618643522/47624402337 (twice-reproduced, bisected locally): a
    // Room-under-Robolectric class running BEFORE the JVM's first mockk use
    // leaves ByteBuddy's self-attach broken for every later mockk class in
    // the fork (JvmMockKGateway clinit dies; AppDatabaseMigrationTest +
    // LogDaoProjectionTest poison deterministically, the mockk-using
    // Robolectric class does not). The documented cure for this exact
    // failure: load the agent at JVM STARTUP via -javaagent instead of
    // self-attach, so the Robolectric sandbox never meets a second attach.
    testImplementation("io.mockk:mockk-agent-jvm:${libs.versions.mockk.get()}")
    // TASK-764: the round-trip symmetry test enumerates the spec's
    // constructor by reflection; it sat on the classpath transitively via
    // robolectric/mockk, but a direct pin keeps that from being an accident.
    testImplementation(kotlin("reflect"))
    testImplementation(libs.coroutines.test)
    testImplementation(libs.mockwebserver)
    testImplementation(libs.androidx.test.core.ktx)
    testImplementation(libs.androidx.test.ext.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.compose.ui.test.junit4)
    testImplementation(libs.compose.ui.test.manifest)

    // Hilt testing
    testImplementation(libs.hilt.android.testing)
    kspTest(libs.hilt.compiler)
    // TASK-710 review F3: the kotlin-metadata-jvm force-pins added for Hilt
    // 2.58 (its 2.2.20 reader could not read Kotlin 2.4 metadata) are
    // REMOVED - their own drop condition (Hilt 2.59+ on AGP 9) is met by
    // hilt 2.60.1; keeping them would downgrade Hilt's own newer reader.
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.espresso.core)
    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.compose.ui.test.junit4)
}

// Apply Firebase plugins only for playStore builds (and IDE syncs, which run no
// assemble/bundle task). The fdroid flavor builds without google-services.json.
val buildingFdroidOnly = gradle.startParameter.taskNames.any { it.contains("Fdroid", true) } &&
    !gradle.startParameter.taskNames.any { it.contains("PlayStore", true) }
if (!buildingFdroidOnly) {
    apply(plugin = "com.google.gms.google-services")
    apply(plugin = "com.google.firebase.crashlytics")
}

// Environmental isolation: test workers default java.io.tmpdir to the machine
// tmpfs, whose per-USER quota is shared with every other session on this
// workstation (a neighbor's 12G burst makes the whole suite fail with Disk
// quota exceeded). -PtestTmpDir=<path> redirects ONLY the test JVMs' tmpdir
// (TemporaryFolder, native extractions); the daemon and build caches are
// unaffected. Used by the overnight runs; nothing changes without the flag.
if (project.hasProperty("testTmpDir")) {
    tasks.withType<Test>().configureEach {
        systemProperty("java.io.tmpdir", project.property("testTmpDir").toString())
    }
}

// TASK-387: -Pbyteman wires the agent into every Test JVM. Tests opt in by
// assuming the byteman.agent system property (JUnit4 Assume; JUnit5 has
// @EnabledIfSystemProperty); without the property the suite is identical
// (no agent, no rules, gated tests skipped).
if (project.hasProperty("byteman")) {
    tasks.withType<Test>().configureEach {
        val agentJar = bytemanAgent.singleFile
        jvmArgs(
            // Single canonical rules file (Byteman 4.0.27 rejects a directory in script:);
            // race targets append their RULE blocks to rules.btm, no build change needed.
            "-javaagent:$agentJar=script:${rootDir}/app/src/test/resources/byteman/rules.btm",
            "-Dorg.jboss.byteman.verbose=true",
        )
        systemProperty("byteman.agent", "true")
    }
}
