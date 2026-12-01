import com.android.build.api.artifact.SingleArtifact
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Properties

val localProperties = Properties()
val localPropertiesFile = rootProject.file("local.properties")
if (localPropertiesFile.exists()) {
    localProperties.load(localPropertiesFile.inputStream())
}

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.hilt)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

// ---------------------------------------------------------------------------
// Build identity (PR #1066): every build must be able to say which commit it is.
//
// The receipt: a field-data pull on 2026-09-05 had to INFER the phone's build
// from the ABSENCE of log lines, because `:app:installDebug` reported the same
// `versionName=0.230.0` for a branch build as for the master build it replaced.
// So the git sha rides the versionName, BuildConfig, the startup INFO line, and
// the periodic PipelineStats summary.
//
// Fail-safe by construction: every git read is wrapped, and a missing git / a
// non-repo checkout (a source zip, a CI shallow export without .git) yields
// "nogit" rather than failing the build.
// ---------------------------------------------------------------------------

/**
 * Runs a git command through `providers.exec` (configuration-cache friendly) and returns its
 * trimmed stdout, or `null` if git is absent, this is not a repo, or the command failed.
 */
fun gitOutput(vararg args: String): String? = try {
    val out = providers.exec {
        commandLine("git", *args)
        workingDir = rootDir
        isIgnoreExitValue = true
    }
    if (out.result.get().exitValue == 0) out.standardOutput.asText.get().trim().ifEmpty { null }
    else null
} catch (_: Exception) {
    null
}

val gitSha: String = gitOutput("rev-parse", "--short=8", "HEAD") ?: "nogit"

/**
 * Working tree dirty? `.idea/` paths are EXCLUDED on purpose: Android Studio rewrites
 * `.idea/gradle.xml` constantly, so counting it would mark every developer build `.dirty`
 * and the marker would stop meaning anything. [ciLogs] are excluded too (#1465): PR CI tees each Gradle run's
 * output into the checkout root (`./gradlew … | tee gate.log`), so the untracked file exists while that run
 * configures, and every CI APK came out `.dirty`.
 */
val ciLogs = setOf("compile.log", "gate.log", "screenshots.log")
val gitDirty: Boolean = (gitOutput("status", "--porcelain") ?: "")
    .lineSequence()
    .map { it.trim() }
    .filter { it.isNotEmpty() }
    // porcelain v1 is `XY <path>`; a rename is `R  old -> new` — take the last path either way.
    .map { line -> line.substringAfter(' ').trim().trim('"').substringAfterLast("-> ").trim('"') }
    .any { !it.startsWith(".idea/") && it !in ciLogs }

/**
 * Configuration-time wall clock. Deliberately NOT `Instant.now()` inside a task: the value must
 * be baked into `BuildConfig`, which is generated from configuration. Note that under an ENABLED
 * configuration cache a reused configuration would freeze this at the cached instant — the sha is
 * the identity that matters, this is only a convenience.
 */
val buildTimeMs: Long = System.currentTimeMillis()

/** A build's versionName: the marketing version, then `+<sha>`, then `.dirty` for an uncommitted tree. */
fun versionNameFor(base: String): String = "$base+$gitSha" + if (gitDirty) ".dirty" else ""

// ---------------------------------------------------------------------------
// #1414: three builds, one table of what differs between them.
//
// - `release` is the Play build. Play allows `isAccessibilityTool="true"` only for disability tools, so it
//   declares false, and it does not offer Screen events (wide event receipt).
// - `sideload` is the build from outside Play: a release build (no debug extras: the library modules serve it
//   their `release` variant, so captures and census bind their no-op sinks) whose only differences from Play
//   are the two below. Android 14+ shows Uber's offer pop-up only to a service that declares the flag true.
// - `debug` is the developer's test build; it keeps its application ID, signing key and versionCode. It is the one
//   build that also reads the registry platforms outside the baseline set (Instacart Shopper, Walmart Spark), so a
//   tester who drives them feeds their unrecognized screens to the census (#170, dev 2026-11-09), and the one build
//   that bundles the unbound rules scope (`matchers/rules-unbound/`, Instacart's first ruleset, #1712).
//
// Every per-build fact below derives from this table. `AccessibilityToolFlagGuardTest` pins its rows.
// ---------------------------------------------------------------------------

/**
 * What one build declares: the accessibility-tool flag, whether it offers Screen events, and whether it reads the
 * registry platforms outside the baseline set (`Platform.readable`, `Platform.bound = false`). A build that reads
 * them also bundles the unbound rules scope (#1712, below); every other build bundles the baseline rules only.
 */
data class Distribution(val accessibilityTool: Boolean, val wideEventReceipt: Boolean, val readsUnboundPlatforms: Boolean)

val distribution = mapOf(
    "debug" to Distribution(accessibilityTool = true, wideEventReceipt = true, readsUnboundPlatforms = true),
    "release" to Distribution(accessibilityTool = false, wideEventReceipt = false, readsUnboundPlatforms = false),
    "sideload" to Distribution(accessibilityTool = true, wideEventReceipt = true, readsUnboundPlatforms = false),
)

/**
 * Reads a release-style signing key from the environment (CI: `<envPrefix>KEYSTORE_PATH`, `STORE_PASSWORD`,
 * `KEY_ALIAS`, `KEY_PASSWORD`) or `local.properties` (`<propPrefix>.path`, `.store.password`, `.key.alias`,
 * `.key.password`). Unset leaves the config empty, so the build comes out unsigned: never a default key.
 */
fun com.android.build.api.dsl.ApkSigningConfig.signFrom(envPrefix: String, propPrefix: String) {
    val keystorePath = System.getenv("${envPrefix}KEYSTORE_PATH")
        ?: localProperties.getProperty("$propPrefix.path")
    val storePass = System.getenv("${envPrefix}STORE_PASSWORD")
        ?: localProperties.getProperty("$propPrefix.store.password")
    val keyAliasVal = System.getenv("${envPrefix}KEY_ALIAS")
        ?: localProperties.getProperty("$propPrefix.key.alias")
    // The key password is optional: without it the store password is used.
    val keyPass = System.getenv("${envPrefix}KEY_PASSWORD")
        ?: localProperties.getProperty("$propPrefix.key.password")

    if (keystorePath != null) {
        storeFile = rootProject.file(keystorePath)
        storePassword = storePass
        keyAlias = keyAliasVal
        keyPassword = keyPass.takeIf { !it.isNullOrBlank() } ?: storePass
    }
}


android {
    namespace = "cloud.trotter.log.gig"
    compileSdk = 36

    defaultConfig {
        applicationId = "cloud.trotter.log.gig"
        minSdk = 30
        targetSdk = 36
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // Every local build, and the debug build everywhere, has code 1. It must NOT be derived
        // from git (a commit count, a timestamp): Android refuses to install an APK whose code is
        // LOWER than the installed one, so a derived code would make a branch build fail to install
        // over a newer master build (INSTALL_FAILED_VERSION_DOWNGRADE). The build's identity rides
        // versionName + BuildConfig.GIT_SHA instead. Only a tag's release run sets a real code, and
        // only for the Play and sideload builds (`giglogVersionCode`, below the android block), so
        // the developer's local debug builds keep installing over a CI debug one.
        versionCode = 1

        // The base marketing version, hand-bumped. The `+<sha>` suffix is what makes each
        // build self-identifying; `.dirty` marks an uncommitted working tree. A release tag must
        // equal this value (.github/workflows/release.yml refuses one that does not).
        val baseVersionName = "0.233.1"
        versionName = versionNameFor(baseVersionName)

        buildConfigField("String", "GIT_SHA", "\"$gitSha\"")
        buildConfigField("long", "BUILD_TIME_MS", "${buildTimeMs}L")

        // #170: the in-app privacy link opens PRIVACY.md as of the commit this build was made from
        // (`PrivacyDisclosure.urlAt`). A `.dirty` or no-git build has no such commit, so it opens master.
        val privacyRef = if (gitDirty || gitSha == "nogit") "master" else gitSha
        buildConfigField("String", "PRIVACY_REF", "\"$privacyRef\"")
    }

    signingConfigs {
        // #1469: the test build signs with one PRIVATE key, so every CI run and every local build signs it
        // the same way and an update installs in place. Private because the test build holds real field
        // data and census credentials: a published key would let anyone sign an accepted update. CI passes
        // DEBUG_KEYSTORE_PATH + DEBUG_KEYSTORE_PASSWORD (repo secrets); the laptop sets
        // giglog.debugKeystore.path + giglog.debugKeystore.passwordFile in ~/.gradle/gradle.properties.
        // Without either, Android's default debug key signs, as before.
        getByName("debug") {
            fun nonBlank(value: String?) = value?.trim()?.takeIf { it.isNotEmpty() }
            val envPath = nonBlank(System.getenv("DEBUG_KEYSTORE_PATH"))
            val propPath = nonBlank(providers.gradleProperty("giglog.debugKeystore.path").orNull)
            // One source at a time: CI's environment when it sets a path, else the laptop's properties.
            val (path, password) = when {
                envPath != null -> envPath to nonBlank(System.getenv("DEBUG_KEYSTORE_PASSWORD"))
                propPath != null -> {
                    val passFile = nonBlank(providers.gradleProperty("giglog.debugKeystore.passwordFile").orNull)
                        ?.let { file(it) }
                    require(passFile?.isFile == true) {
                        "giglog.debugKeystore.path is set but giglog.debugKeystore.passwordFile is missing or unreadable"
                    }
                    propPath to nonBlank(passFile!!.readText())
                }
                else -> null to null // not configured: Android's default debug key signs
            }
            if (path != null) {
                require(file(path).isFile) { "debug keystore not found at $path" }
                require(password != null) { "debug keystore at $path has no password configured" }
                storeFile = file(path)
                storePassword = password
                keyAlias = "giglogdebug"
                keyPassword = password
            }
        }
        // The Play build's upload key (KEYSTORE_PATH …, or local.properties keystore.*).
        create("release") { signFrom(envPrefix = "", propPrefix = "keystore") }
        // The sideload build's own key (SIDELOAD_KEYSTORE_PATH …, or local.properties sideload.keystore.*).
        create("sideload") { signFrom(envPrefix = "SIDELOAD_", propPrefix = "sideload.keystore") }
    }

    buildTypes {
        debug {
            // The sideloaded test build installs beside the Play build: Android refuses to replace an
            // app signed with a different key, so the two need different application IDs (#1411).
            applicationIdSuffix = ".debug"
        }
        // The Play build (#1414).
        release {
            // R8 posture (#434): minify stays OFF until the remaining
            // reflective surfaces are keep-ruled or removed — Gson over
            // EventMetadata in GigLogApplication.createMetadata(), and
            // kotlinx-serialization's generated serializers are safe but
            // unaudited under shrinking. The hot-path reflection that made
            // this dangerous (EffectMap's gate extraction) was replaced by
            // sealed ParsedFields.toFieldMap() in #434. Flipping this on
            // without that audit silently breaks reflective code paths.
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        // #1414: the build from outside Play. `initWith(release)` keeps it not debuggable with the same minify
        // posture; `matchingFallbacks` makes every library module serve it its `release` variant, which binds
        // the no-op capture and census sinks (`BuildConfig.DEBUG` is false everywhere). Its own suffix lets it
        // install beside the Play build, which is signed with a different key.
        create("sideload") {
            initWith(getByName("release"))
            applicationIdSuffix = ".sideload"
            matchingFallbacks += listOf("release")
            signingConfig = signingConfigs.getByName("sideload")
        }
        configureEach {
            val facts = distribution.getValue(name)
            buildConfigField("boolean", "WIDE_EVENT_RECEIPT_OFFERED", facts.wideEventReceipt.toString())
            buildConfigField("boolean", "ACCESSIBILITY_TOOL", facts.accessibilityTool.toString())
            buildConfigField("boolean", "READS_UNBOUND_PLATFORMS", facts.readsUnboundPlatforms.toString())
        }
    }

    // #1414: main's accessibility_service_config.xml declares isAccessibilityTool="false" (the Play posture, so
    // a build left out of this wiring fails toward what Play accepts). A build whose row says true gets the
    // overlay copy that declares true. #170: a build that reads the unbound platforms needs a wider packageNames,
    // so it carries its own copy in its build-type source set (src/debug/res/xml) and does NOT get the overlay:
    // the overlay dir joins that same source set at the same priority, and two copies there would collide.
    sourceSets {
        distribution.filterValues { it.accessibilityTool && !it.readsUnboundPlatforms }.keys.forEach { buildType ->
            maybeCreate(buildType).res.directories.add("$projectDir/src/accessibilityTool/res")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    testOptions {
        // Robolectric needs the compiled app resources (not just the SDK's) to resolve a
        // @StringRes id via a real Context — e.g. AnalyticsTabTest's resolved-label guard (#428).
        // Without this, Context.getString() throws Resources.NotFoundException in a unit test.
        unitTests.isIncludeAndroidResources = true
        // #1463: `-PscreenShots=true` renders the key-screen screenshots (`*ScreenshotsTest`) into
        // build/outputs/screenshots for PR CI's `screenshots-<pr>` artifact. Without the property the
        // classes compile and never run, so the gate stays free of them.
        val screenShots = providers.gradleProperty("screenShots").orNull == "true"
        val shotsDir = layout.buildDirectory.dir("outputs/screenshots").get().asFile
        unitTests.all { test ->
            test.jvmArgs("-XX:+EnableDynamicAgentLoading")

            test.systemProperty("giglog.screenshots.dir", shotsDir.absolutePath)
            test.systemProperty("roborazzi.test.record", screenShots.toString())
            if (screenShots) {
                // A cached test task must never stand in for a render, and the render's results go
                // to their own directories so the gate's JUnit XML is never replaced.
                test.outputs.dir(shotsDir)
                test.outputs.upToDateWhen { false }
                test.outputs.cacheIf { false }
                test.reports.junitXml.outputLocation.set(layout.buildDirectory.dir("test-results/screenshots"))
                test.binaryResultsDirectory.set(layout.buildDirectory.dir("test-results/screenshots-bin"))
            } else {
                test.filter.excludeTestsMatching("*ScreenshotsTest")
            }

            // Forward the parse-output golden regen flag to the forked test JVM
            // (#433/#462): `-DupdateParseGolden=true` is set on the Gradle JVM,
            // but the test runs in a fork — without this it never reaches
            // System.getProperty(...) and the documented regen silently no-ops.
            System.getProperty("updateParseGolden")?.let {
                test.systemProperty("updateParseGolden", it)
            }
            // #1160 review AI1: same forwarding for the framework-class inventory regen.
            System.getProperty("updateFrameworkClasses")?.let {
                test.systemProperty("updateFrameworkClasses", it)
            }
            // #1173: same forwarding for the census server conformance golden export.
            System.getProperty("exportCensusGolden")?.let {
                test.systemProperty("exportCensusGolden", it)
            }

            // Two families are excluded from an UNFILTERED sweep. Both stay runnable by
            // name (`--tests "*Foo*"` sets commandLineIncludePatterns, so the whole block
            // is skipped). Done in doFirst because --tests is only applied to the filter
            // at execution time.
            //
            // 1. JUnit @Suite aggregators (e.g. AllMatchersSuite) re-run their member
            //    classes, so during a broad sweep the members would run twice — once
            //    directly, once via the suite.
            // 2. Corpus-MUTATING intake tools (#941, review §4.4 item 5). InboxProcessorTest
            //    and UnknownScreenAnalysisTest redact/move/prune/delete files under
            //    `src/test/resources/snapshots/` as their normal operation — they are the
            //    documented triage workflow, not verification. On CI they are no-ops only
            //    because INBOX/ is gitignored and therefore empty there; that is luck, not a
            //    guarantee, and a developer's local sweep DOES hit a populated INBOX and
            //    silently rewrites the corpus mid-sweep. The exclusion makes "a sweep never
            //    mutates the corpus" structural. Run them deliberately:
            //      ./gradlew :app:testDebugUnitTest --tests "*InboxProcessorTest"
            val corpusMutatingIntakeTests = listOf(
                "*InboxProcessorTest",
                "*UnknownScreenAnalysisTest",
            )
            test.doFirst {
                val filter = test.filter as
                    org.gradle.api.internal.tasks.testing.filter.DefaultTestFilter
                if (filter.commandLineIncludePatterns.isEmpty()) {
                    filter.excludeTestsMatching("*Suite")
                    corpusMutatingIntakeTests.forEach(filter::excludeTestsMatching)
                }
            }
        }
    }

    viewBinding.enable = true

    buildFeatures {
        viewBinding = true
        compose = true
        buildConfig = true
    }

    // #1162: PR CI gates only `:app:lintVitalRelease`. With `checkDependencies` the one vital run also analyzes
    // every library module, and the root `lint.xml` (the severity owner) promotes `NewApi` to fatal there too.
    lint {
        checkDependencies = true
    }
}

// ---------------------------------------------------------------------------
// #1712: which rules each build bundles. `:core:pipeline` adds the BASELINE rules (matchers/rules/) to every
// variant's assets. This module adds the UNBOUND scope (matchers/rules-unbound/, platforms outside the baseline
// set) only to the builds whose `distribution` row reads the unbound platforms: the table decides, never a build
// type name. `verify<Variant>BundledRules` then reads each variant's MERGED assets (the input to packaging) and
// requires its `rules/` tree to be exactly that set, shadow files included; `verifyBundledRules` runs all three
// and PR CI runs it. Release CI also checks the built APKs' entries (.github/workflows/release.yml).
// ---------------------------------------------------------------------------
val pipelineBuildDir: DirectoryProperty = project(":core:pipeline").layout.buildDirectory

/** Copies `:core:pipeline`'s import of the unbound scope into this module's generated assets (`rules/`). */
abstract class UnboundRulesAssets : DefaultTask() {
    @get:InputDirectory
    abstract val source: DirectoryProperty

    @get:OutputDirectory
    abstract val outDir: DirectoryProperty

    @TaskAction
    fun run() {
        val out = outDir.get().asFile
        out.deleteRecursively()
        source.get().asFile.copyRecursively(out)
    }
}

val unboundRulesAssets = tasks.register<UnboundRulesAssets>("unboundRulesAssets") {
    group = "matchers"
    description = "The unbound rules scope as generated assets, for the builds that read the unbound platforms."
    dependsOn(":core:pipeline:importUnboundMatchersRules")
    source.set(pipelineBuildDir.map { it.dir("generated/rules-unbound") })
}

/** Fails unless a variant's merged `rules/` assets are exactly the baseline, plus the unbound scope when it reads it. */
abstract class VerifyBundledRules : DefaultTask() {
    @get:InputDirectory
    abstract val mergedAssets: DirectoryProperty

    @get:InputDirectory
    abstract val baseline: DirectoryProperty

    @get:Optional
    @get:InputDirectory
    abstract val unbound: DirectoryProperty

    @get:Input
    abstract val variantName: Property<String>

    @get:OutputFile
    abstract val receipt: RegularFileProperty

    private fun rulesTree(root: File): Map<String, ByteArray> {
        val rules = File(root, "rules")
        return rules.walkTopDown().filter { it.isFile }
            .associate { it.relativeTo(rules).invariantSeparatorsPath to it.readBytes() }
    }

    @TaskAction
    fun run() {
        val expected = LinkedHashMap(rulesTree(baseline.get().asFile))
        unbound.orNull?.let { dir ->
            rulesTree(dir.asFile).forEach { (path, bytes) ->
                if (expected.put(path, bytes) != null) throw GradleException("rules/$path is in both rules scopes")
            }
        }
        val merged = rulesTree(mergedAssets.get().asFile)
        val missing = expected.keys - merged.keys
        val extra = merged.keys - expected.keys
        val changed = (expected.keys intersect merged.keys).filterNot { expected.getValue(it).contentEquals(merged.getValue(it)) }
        if (missing.isNotEmpty() || extra.isNotEmpty() || changed.isNotEmpty()) {
            throw GradleException(
                "${variantName.get()}: merged assets rules/ is not the scoped rule set " +
                    "(missing $missing, unexpected $extra, different $changed)",
            )
        }
        val listing = merged.keys.sorted().joinToString("\n", postfix = "\n")
        receipt.get().asFile.apply { parentFile.mkdirs() }.writeText(listing)
        logger.lifecycle("${variantName.get()}: bundled rules = ${merged.keys.sorted()}")
    }
}

androidComponents {
    onVariants { variant ->
        val readsUnbound = distribution.getValue(requireNotNull(variant.buildType)).readsUnboundPlatforms
        if (readsUnbound) {
            variant.sources.assets?.addGeneratedSourceDirectory(unboundRulesAssets, UnboundRulesAssets::outDir)
        }
        tasks.register<VerifyBundledRules>("verify${variant.name.replaceFirstChar { it.uppercase() }}BundledRules") {
            group = "verification"
            description = "Checks that the ${variant.name} build's merged assets carry exactly its scoped rules (#1712)."
            dependsOn(":core:pipeline:importMatchersRules")
            mergedAssets.set(variant.artifacts.get(SingleArtifact.ASSETS))
            baseline.set(pipelineBuildDir.map { it.dir("generated/assets/importMatchersRules") })
            if (readsUnbound) unbound.set(unboundRulesAssets.flatMap { it.outDir })
            variantName.set(variant.name)
            receipt.set(layout.buildDirectory.file("bundled-rules/${variant.name}.txt"))
        }
    }
}

tasks.register("verifyBundledRules") {
    group = "verification"
    description = "Checks every build's merged rules assets against its distribution row (#1712)."
    dependsOn(distribution.keys.map { "verify${it.replaceFirstChar { c -> c.uppercase() }}BundledRules" })
}

// #1415: a tag's release run passes the version it read from the tag. The code rule
// (major*1_000_000 + minor*1_000 + patch) and its bounds live in .github/workflows/release.yml;
// this only applies the result, to the Play and sideload builds. The debug build is never
// overridden. The name keeps the `+<sha>` suffix, so a tagged build names its commit like any other.
val tagVersionCode: Int? = providers.gradleProperty("giglogVersionCode").orNull?.let { raw ->
    requireNotNull(raw.toIntOrNull()?.takeIf { it in 1..2_100_000_000 }) {
        "giglogVersionCode must be an integer from 1 to 2100000000, got '$raw'"
    }
}
val tagVersionName: String? = providers.gradleProperty("giglogVersionName").orNull?.trim()?.ifEmpty { null }
require((tagVersionCode == null) == (tagVersionName == null)) {
    "set giglogVersionCode and giglogVersionName together, or neither"
}

androidComponents {
    val tagCode = tagVersionCode
    val tagName = tagVersionName
    if (tagCode != null && tagName != null) {
        listOf("release", "sideload").forEach { buildType ->
            onVariants(selector().withBuildType(buildType)) { variant ->
                variant.outputs.forEach { output ->
                    output.versionCode.set(tagCode)
                    output.versionName.set(versionNameFor(tagName))
                }
            }
        }
    }
}

dependencies {
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)

    debugImplementation(libs.androidx.ui.tooling)

    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.fragment.ktx)
    implementation(libs.androidx.hilt.navigation.compose)
    implementation(libs.androidx.hilt.work)
    implementation(libs.androidx.lifecycle.livedata.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.material.icons.extended)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.navigation.fragment.ktx)
    implementation(libs.androidx.navigation.ui.ktx)
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.google.code.gson)
    implementation(libs.hilt.android)
    implementation(libs.kotlinx.coroutines.play.services)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.material)
    implementation(libs.play.services.location)
    implementation(libs.reorderable)
    testImplementation(libs.androidx.work.testing)
    testImplementation(libs.okhttp)
    // #640: the rules feed acceptance tests fetch from an HTTPS fake server, as :core:data's feed tests do.
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.okhttp.tls)
    testImplementation(libs.robolectric)
    // #1463: Roborazzi captures the key-screen screenshots (ScreenshotsTest, run only with -PscreenShots=true).
    testImplementation(libs.roborazzi)
    // #1333: Compose UI tests under Robolectric (the HUD's reactivity rules are tested here).
    testImplementation(libs.androidx.ui.test.junit4)
    // Debug only: the Compose tests live in src/testDebug. :app's debug manifest keeps the host activity unexported.
    debugImplementation(libs.androidx.ui.test.manifest)
    implementation(libs.timber)
    implementation(platform(libs.androidx.compose.bom))

    implementation(project(":core:data"))
    implementation(project(":core:database"))
    implementation(project(":core:datastore"))
    implementation(project(":core:designsystem"))
    implementation(project(":core:location"))
    implementation(project(":core:network"))
    implementation(project(":core:pipeline"))
    // #1160 review AD4: the census corpus tests' frame-rule-off diagnostic (test fixtures only).
    testImplementation(testFixtures(project(":core:pipeline")))
    implementation(project(":core:state"))
    implementation(project(":domain"))
    implementation(project(":feature:settings"))
    implementation(project(":feature:setup"))
    implementation(project(":feature:dashboard"))
    implementation(project(":feature:bubble"))

    ksp(libs.androidx.hilt.compiler)
    ksp(libs.hilt.compiler)

    testImplementation(testFixtures(project(":domain")))
    testImplementation(libs.junit)
    testImplementation(libs.mockito.core)
    testImplementation(libs.mockito.kotlin)
    testImplementation(libs.kotlinx.coroutines.test)
    // #590 — standalone kotest-property (Arb/checkAll/forAll) for the phase-2
    // ingestion property tests that live in the app test tree (they need
    // TestRulesetFactory + SessionReplay, which resolve here). Same runner-agnostic
    // JUnit-4 usage as :core:pipeline; NOT the Kotest runner, NOT jqwik/Jazzer.
    testImplementation(libs.kotest.property)
    // #314 — Robolectric DAO round-trip tests build an in-memory GigLogDatabase;
    // Room's builder API is only transitively runtime-visible via :core:database
    // (implementation), so surface it on the test compile classpath. room-ktx (the
    // suspend/Flow DAO runtime) is already transitive on the test runtime classpath.
    testImplementation(libs.androidx.room.runtime)
}

kotlin {
    compilerOptions {
        jvmTarget.assign(JvmTarget.JVM_21)
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

// #635 — recognition rules are GENERATED (matchers/rules/*.json5 canonicalized by
// :core:pipeline:importMatchersRules), not committed under assets/rules/. JVM unit
// tests read them off the filesystem via TestRulesetFactory and do NOT run AGP
// asset merge, so make the generate task an explicit predecessor of every unit-test
// task (testDebugUnitTest / testReleaseUnitTest). Without this the generated dir can
// be absent/stale on a clean build and TestRulesetFactory would fail fast.
tasks.withType<Test>().configureEach {
    dependsOn(":core:pipeline:importMatchersRules")
    // #1712: `TestRulesetFactory.rulesDir` is the full test corpus (baseline + unbound scopes).
    dependsOn(":core:pipeline:rulesTestCorpus")
}
// #1160 review AK4 — the census framework-class inventory is generated from the RELEASE runtime classpath
// (plus the compileSdk boot classpath, i.e. android.jar), never the debug one: debug-only artifacts
// (`androidx.compose.ui.tooling.*`, leakcanary) must not be exempted. This task only LISTS the jars;
// `FrameworkClassInventoryTest` scans them (diff, or regenerate with -DupdateFrameworkClasses=true).
abstract class CensusReleaseClasspath : DefaultTask() {
    @get:InputFiles
    abstract val jars: ConfigurableFileCollection

    @get:OutputFile
    abstract val out: RegularFileProperty

    @TaskAction
    fun run() {
        val list = jars.files.filter { it.isFile && it.name.endsWith(".jar") }.map { it.absolutePath }.sorted()
        if (list.isEmpty()) throw GradleException("censusReleaseClasspath resolved no jars")
        out.get().asFile.apply { parentFile.mkdirs() }.writeText(list.joinToString("\n", postfix = "\n"))
    }
}

val censusReleaseClasspath = tasks.register<CensusReleaseClasspath>("censusReleaseClasspath") {
    group = "census"
    description = "Lists the release runtime classpath jars + android.jar for the census framework-class inventory."
    jars.from(
        configurations.named("releaseRuntimeClasspath").map { cfg ->
            cfg.incoming.artifactView {
                attributes { attribute(Attribute.of("artifactType", String::class.java), "android-classes-jar") }
            }.files
        },
    )
    jars.from(androidComponents.sdkComponents.bootClasspath)
    out.set(layout.buildDirectory.file("census/release-classpath.txt"))
}

tasks.withType<Test>().configureEach {
    dependsOn(censusReleaseClasspath)
}

// #640: the test-only gig.log rules pin (root `feedTestPins`, see the root build file) goes first on the unit-test
// classpath, ahead of feed-contract's shipped pin file. Prepended at execution so AGP's own classpath wiring stays as is.
val feedTestPins = files(rootProject.layout.buildDirectory.dir("feed-test-pins"))
tasks.withType<Test>().configureEach {
    dependsOn(":feedTestPins")
    doFirst { classpath = feedTestPins + classpath }
}
