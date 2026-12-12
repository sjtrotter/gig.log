// Top-level build file where you can add configuration options common to all sub-projects/modules.
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.compose.compiler) apply false
    alias(libs.plugins.hilt) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.jetbrains.kotlin.jvm) apply false
    alias(libs.plugins.android.library) apply false
}

// #1173: explicit alias for the included build's tests; :domain:test supplies the lifecycle hook.
tasks.register("censusContractTest") {
    dependsOn(gradle.includedBuild("census-contract").task(":test"))
}
tasks.register("feedContractTest") {
    dependsOn(gradle.includedBuild("feed-contract").task(":test"))
}

// #640: a test-only gig.log rules pin. The shipped pin file (feed-contract/pins/feed-pins.json) holds no rules key yet,
// and FeedTrust takes gig.log's keys only from the classpath file `/feed-pins.json`, with no call that takes a key. So
// the unit tests of :core:pipeline and :app put this generated pin file AHEAD of the shipped one on their test
// classpath and sign rules feeds with its private keys: the real verifier path, through FeedTrust.shipped(). The keys
// are generated here, once per clean build, never committed, and never reach an APK (a test classpath only).
abstract class FeedTestPins : DefaultTask() {
    @get:OutputDirectory
    abstract val outDir: DirectoryProperty

    @TaskAction
    fun run() {
        val generator = java.security.KeyPairGenerator.getInstance("EC").apply {
            initialize(java.security.spec.ECGenParameterSpec("secp256r1"))
        }
        val primary = generator.generateKeyPair()
        val backup = generator.generateKeyPair()
        val b64 = java.util.Base64.getEncoder()
        val out = outDir.get().asFile
        out.deleteRecursively()
        File(out, "feed-test-keys").mkdirs()
        File(out, "feed-pins.json").writeText(
            """{"format_version":1,"feeds":{"rules":{"epoch":1,"primary":"${b64.encodeToString(primary.public.encoded)}",""" +
                """"backup":"${b64.encodeToString(backup.public.encoded)}"}}}""",
        )
        File(out, "feed-test-keys/rules-primary.pk8").writeText(b64.encodeToString(primary.private.encoded))
        File(out, "feed-test-keys/rules-backup.pk8").writeText(b64.encodeToString(backup.private.encoded))
    }
}
tasks.register<FeedTestPins>("feedTestPins") {
    description = "Generates the test-only gig.log rules pin and its keys for unit tests (#640)."
    outDir.set(layout.buildDirectory.dir("feed-test-pins"))
}

// #1784: the modules whose unit tests may come from the build cache. Each one's tests read nothing off disk outside
// Gradle's declared inputs (a temp folder or a classpath resource is fine; a source scan, the Room schemas, the census
// conformance vectors or the generated rule assets are not). A module joins only after a grep of its test sources.
val cacheableTestModules = setOf(
    ":core:data", // temp folders and Robolectric's own app dirs only
    ":core:datastore", // DataStore files in a TemporaryFolder only
    ":core:designsystem", // no file access
    ":core:location", // no file access
    ":core:network", // no file access (MockWebServer and in-memory payloads)
    ":feature:bubble", // no file access; the screenshot render, the one writer, already opts out of the cache
    ":feature:setup", // no file access
)

// Warnings-as-errors gate (#841): every Kotlin compilation in every module fails on ANY
// warning — hand-written or KSP-generated. A deliberate exception (e.g. the minSdk-30
// areBubblesAllowed fallback) gets a site-local @Suppress with a justifying comment, never
// a global opt-out. (The matchers included build has no Kotlin compilation; the census-contract
// and feed-contract included builds gate themselves — see their build files.)
subprojects {
    val cacheableTests = path in cacheableTestModules
    tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompilationTask<*>>().configureEach {
        compilerOptions.allWarningsAsErrors.set(true)
    }

    // JDK-25 test-worker noise (#841): third-party jars (robolectric, conscrypt, the
    // datastore protobuf) trip the native-access / sun.misc.Unsafe JVM notices on modern
    // JDKs. Not our code and not compiler-gateable — silenced at the test JVM. Version-
    // gated: CI runs JDK 21, where --sun-misc-unsafe-memory-access doesn't exist (23+)
    // and the notices don't fire anyway.
    tasks.withType<Test>().configureEach {
        // #590 property tests are memory-hungry by design — the recursion-fuzz suite
        // builds 100k-deep JSON structures and the mapper/classify fuzzers churn large
        // Mockito-inline mock graphs — and share one forked worker. Gradle's default
        // 512m test heap sat right at the edge (RuleCompileRecursionPropertyTest OOM'd
        // once a sibling fuzzer's footprint landed in the same JVM). Raise it so the
        // whole module fits deterministically; version-independent, so CI (JDK 21) gets
        // the same headroom.
        maxHeapSize = "2g"
        // #1450: tests read the generated rule assets and other repo files off disk without declaring them as inputs,
        // so a cached result could pass a change its tests never ran against. Only `cacheableTestModules` opt back in.
        if (!cacheableTests) outputs.doNotCacheIf("reads repo files off disk as undeclared inputs") { true }
        // #1515: on CI, one line per test class as it starts, so a hung test is the class with a START line and no
        // JUnit XML (the job timeout kills the task before it writes one; run 41345313754 hung ~48 min unnamed).
        if (System.getenv("CI") == "true") {
            addTestListener(object : org.gradle.api.tasks.testing.TestListener {
                override fun beforeSuite(suite: org.gradle.api.tasks.testing.TestDescriptor) {
                    suite.className?.let { logger.lifecycle("$path START $it") }
                }
                override fun afterSuite(suite: org.gradle.api.tasks.testing.TestDescriptor, result: org.gradle.api.tasks.testing.TestResult) = Unit
                override fun beforeTest(testDescriptor: org.gradle.api.tasks.testing.TestDescriptor) = Unit
                override fun afterTest(testDescriptor: org.gradle.api.tasks.testing.TestDescriptor, result: org.gradle.api.tasks.testing.TestResult) = Unit
            })
        }
        // #1093: print the assertion MESSAGE of a failing test, not just its class + line — the
        // PR CI log was the only test runner available (host memory-starved) and it showed
        // `AssertionError at …Test.kt:282` and nothing else, which is undebuggable at a distance.
        testLogging {
            events("failed")
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            showCauses = true
            showStackTraces = false
        }
        if (JavaVersion.current() >= JavaVersion.VERSION_24) {
            jvmArgs("--enable-native-access=ALL-UNNAMED", "--sun-misc-unsafe-memory-access=allow")
        }
        // Robolectric appends the bootstrap classpath, which trips a harmless CDS
        // "Sharing is only supported for boot loader classes" notice — turn CDS off
        // for test workers rather than ship a permanent noise line.
        jvmArgs("-Xshare:off")

        // #878 — the #590 property/fuzz suite pins a seed per property so PR CI is
        // deterministic (a failure is a reproducible finding, not a dice roll).
        // `-Dgiglog.propExplore=true` flips every property back to unseeded
        // generation at 10x the sample count — the exploration path that keeps breadth
        // OFF the PR path. Gradle passes -D to the daemon, not to the forked test
        // worker, so forward it explicitly. Opt-in only: absent the flag, nothing
        // changes. See `PropSeeds` in :core:pipeline's test source set.
        providers.systemProperty("giglog.propExplore").orNull
            ?.let { explore ->
                systemProperty("giglog.propExplore", explore)
                // Exploration also raises `runTest`'s body budget (default 60 s) for every
                // property at once: coroutines-test reads this property in the forked worker.
                // It is a COMPLETION check, not an interrupt — a CPU-bound checkAll body has no
                // suspension point, so a hung property is bounded only by the job's
                // timeout-minutes. Every nightly from 2026-09-30 (the #1147 node-field widening,
                // ~12 more reads per node) to 10-19 died here on the tree-mapper property at 10×
                // samples (1m34s against 1m), not on the mapper.
                systemProperty("kotlinx.coroutines.test.default_timeout", "20m")
                // Match PropSeeds' opt-in semantics. Include every checkAll owner, not
                // just *PropertyTest; keep this list in sync when adding properties.
                // #1783: also every class whose millisecond budget is nightly-only
                // (`NightlyTiming`, :core:pipeline) — outside this list its timing never runs.
                if (explore.isNotEmpty() && explore.lowercase() !in listOf("false", "0")) {
                    filter {
                        listOf(
                            "SensitiveMarkerEvasionTest",
                            "AccessibilityNodeMapperPropertyTest",
                            "NotificationMapperTotalityTest",
                            "EachAmplificationBoundedTest",
                            "RegexBudgetPropertyTest",
                            "RuleCompileRecursionPropertyTest",
                            "TransformFuzzFailClosedTest",
                            "SkeletonCorpusTest",
                            "ClassifyGateCaptureFuzzTest",
                            "SnapshotSecurityScannerParityTest",
                            "ReviewWordCoverPropertyTest",
                            "SkeletonShapePropertyTest",
                            "FrameWindowsPledgePropertyTest",
                            // Nightly-only wall-clock budgets (NightlyTiming).
                            "RegexReDoSTest",
                            "RuleCorpusCompileBudgetTest",
                            "ShadowWorkerTest",
                        ).forEach { includeTestsMatching("*.$it") }
                    }
                }
            }
        // #1630 — `-Dgiglog.shadowBench=true` runs the shadow engine benchmarks (`LiveMatchBenchmarkTest`,
        // `ShadowEngineBenchmarkTest`, :core:pipeline), which skip themselves otherwise. Forwarded like the flag above.
        providers.systemProperty("giglog.shadowBench").orNull?.let { systemProperty("giglog.shadowBench", it) }
    }
}
