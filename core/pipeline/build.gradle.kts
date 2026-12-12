import java.io.File
import java.text.Normalizer
import java.util.Locale
import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.hilt)
    alias(libs.plugins.ksp)
}

android {
    namespace = "cloud.trotter.log.gig.core.pipeline"
    compileSdk {
        version = release(36)
    }

    defaultConfig {
        minSdk = 30

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        consumerProguardFiles("consumer-rules.pro")
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
    buildFeatures {
        buildConfig = true
    }
    // #1160 review AD4: the frame-rule-OFF `DiagnosticSkeletonBuilder` lives in test fixtures, never `main`.
    testFixtures {
        enable = true
    }
}

dependencies {
    implementation(libs.hilt.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.timber)
    // #1053 — RE2J backs every rule-authored regex (BoundedRegex). A pure-Java
    // linear-time engine: the same implementation runs on the host JVM and on
    // ART, so "accepted => bounded match time" is structural rather than a
    // watchdog Android could never honour. BSD-3-Clause.
    implementation(libs.re2j)

    implementation(project(":domain"))
    // #1160 review AD4: the test-fixture DiagnosticSkeletonBuilder reads the domain model.
    testFixturesImplementation(project(":domain"))
    // #640: TestRulesFeed builds signed rules feeds for this module's tests and :app's.
    testFixturesImplementation(libs.kotlinx.serialization.json)

    ksp(libs.hilt.compiler)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.mockito.kotlin)
    // #244 — UiNodeTest (relocated from :app) exercises android.graphics.Rect via
    // toBoundingBox(); needs a real android_all jar, not the default stub.
    testImplementation(libs.robolectric)
    // #590 — standalone kotest-property (Arb/checkAll/forAll), runner-agnostic:
    // it runs inside plain JUnit-4 @Test bodies via runTest/runBlocking. NOT the
    // Kotest runner, NOT jqwik/Jazzer (both JUnit-Platform-only; this repo is JUnit 4).
    testImplementation(libs.kotest.property)

    // #1053 — one instrumented spot-check that the linear-time bound holds on ART
    // (the device engine is the one the old watchdog could not reach).
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}

// ===========================================================================
// #192 / N1 (#635) — rule-distribution: the matchers build's JSON5 is the SOLE rule
// source, in two scopes (#1712): the baseline matchers/rules/ and the unbound
// matchers/rules-unbound/. The included `matchers` build canonicalizes both; this
// module imports the BASELINE as GENERATED assets/rules/ for every variant, consumed
// by BOTH the APK (via the AGP Variant API asset-merge wiring below) and the unit tests (which
// skip asset merge — see :app testDebugUnitTest dependsOn importMatchersRules).
// There are NO committed assets/rules/*.json anymore. Off-by-default guarding is
// gone: the composite build is the production default.
// See docs/adr/ADR-0009-rule-distribution-channels.md.
// ===========================================================================

// Resolve the canonicalized rules from the included `matchers` build via a
// custom attribute-matched configuration. `includeBuild("matchers")` (root
// settings) substitutes the local build for these coordinates. The custom
// Category attribute keeps AGP variant attributes out of the request, so a
// plain-JVM producer resolves without a "no matching variant" clash.
val matchersRules: Configuration by configurations.creating {
    isCanBeResolved = true
    isCanBeConsumed = false
    attributes {
        attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category::class.java, "matchers-rules"))
    }
}
// #1712: the UNBOUND scope (matchers/rules-unbound/: rulesets for registry platforms outside the
// baseline set) is a separate artifact. This module never bundles it in any variant: `:app` adds it
// to the builds whose `distribution` row reads the unbound platforms, and the full test corpus
// below holds it beside the baseline.
val matchersUnboundRules: Configuration by configurations.creating {
    isCanBeResolved = true
    isCanBeConsumed = false
    attributes {
        attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category::class.java, "matchers-rules-unbound"))
    }
}
dependencies {
    add(matchersRules.name, "cloud.trotter.matchers:matchers:0.0.0-local")
    add(matchersUnboundRules.name, "cloud.trotter.matchers:matchers:0.0.0-local")
}

// Custom task (DirectoryProperty output — required so the AGP Variant API can
// wire it into asset merge; a Sync's File output cannot feed
// addGeneratedSourceDirectory). Copies the resolved canonical rules into
// <outDir>/rules/ so they land at assets/rules/ after merge.
abstract class ImportMatchersRules : DefaultTask() {
    @get:InputFiles
    abstract val source: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outDir: DirectoryProperty

    /** #1712: an empty import is an error for the baseline (no rules at all); the unbound scope may be empty. */
    @get:Input
    abstract val allowEmpty: Property<Boolean>

    init {
        allowEmpty.convention(false)
    }

    @TaskAction
    fun run() {
        val rulesOut = outDir.get().dir("rules").asFile
        rulesOut.deleteRecursively()
        rulesOut.mkdirs()
        var count = 0
        // Shadow files (#1630) go to rules/shadow/, so every reader of rules/*.json sees live files only.
        fun copy(j: File) {
            val dest = if (j.nameWithoutExtension.endsWith("_shadow")) File(rulesOut, "shadow/${j.name}") else File(rulesOut, j.name)
            j.copyTo(dest, overwrite = true)
            count++
        }
        source.files.forEach { f ->
            when {
                f.isDirectory -> f.listFiles { c -> c.isFile && c.extension == "json" }?.forEach { copy(it) }
                f.isFile && f.extension == "json" -> copy(f)
            }
        }
        if (count == 0 && !allowEmpty.get()) {
            throw GradleException(
                "importMatchersRules resolved no rules/*.json from the matchers build " +
                    "(source: ${source.files}). The generated assets/rules/ would be empty.",
            )
        }
        logger.lifecycle("importMatchersRules: imported $count rule file(s) -> ${rulesOut.absolutePath}")
    }
}

val importMatchersRules = tasks.register<ImportMatchersRules>("importMatchersRules") {
    group = "matchers"
    description = "Import canonicalized rules from the matchers build into generated assets/rules/."
    source.from(matchersRules)
}

// #1712: the unbound scope's canonical rules, imported with the same shadow routing. Registered as no
// variant's assets here; `:app` copies this output into the assets of the builds whose row reads the
// unbound platforms.
val importUnboundMatchersRules = tasks.register<ImportMatchersRules>("importUnboundMatchersRules") {
    group = "matchers"
    description = "Import the unbound scope's canonicalized rules (matchers/rules-unbound/) for the builds that read those platforms."
    source.from(matchersUnboundRules)
    outDir.set(layout.buildDirectory.dir("generated/rules-unbound"))
    allowEmpty.set(true)
}

// #1712: the FULL test corpus, baseline plus unbound, in one explicitly named dir. Every whole-corpus
// test reader (this module's and `:app`'s `TestRulesetFactory.rulesDir`) reads this, so a rule in either
// scope is compiled, budgeted and scanned by the same tests. A file name present in both inputs fails
// here, as the matchers build's cross-scope check fails on the source.
abstract class RulesTestCorpus : DefaultTask() {
    @get:InputDirectory
    abstract val baseline: DirectoryProperty

    @get:InputDirectory
    abstract val unbound: DirectoryProperty

    @get:OutputDirectory
    abstract val outDir: DirectoryProperty

    @TaskAction
    fun run() {
        val rulesOut = outDir.get().dir("rules").asFile
        rulesOut.deleteRecursively()
        rulesOut.mkdirs()
        val seen = mutableSetOf<String>()
        listOf(baseline, unbound).forEach { input ->
            val rules = input.get().dir("rules").asFile
            rules.walkTopDown().filter { it.isFile }.forEach { file ->
                val relative = file.relativeTo(rules).invariantSeparatorsPath
                if (!seen.add(relative)) throw GradleException("rulesTestCorpus: '$relative' is in both rules scopes")
                file.copyTo(File(rulesOut, relative))
            }
        }
        logger.lifecycle("rulesTestCorpus: ${seen.size} rule file(s) -> ${rulesOut.absolutePath}")
    }
}

val rulesTestCorpus = tasks.register<RulesTestCorpus>("rulesTestCorpus") {
    group = "matchers"
    description = "Assemble the full test rules corpus (baseline + unbound scopes) that the unit tests read."
    baseline.set(importMatchersRules.flatMap { it.outDir })
    unbound.set(importUnboundMatchersRules.flatMap { it.outDir })
    outDir.set(layout.buildDirectory.dir("generated/rules-test-corpus"))
}

// #1626 (ADR-0011 §15): every letter run of every string literal in the bundled rules, lowercased, as a classpath
// resource (census/review-rule-words.txt): the app's known chrome, which the screen review's allow-list reads beside
// its committed common-word list. Generated from the imported rules on every build, so it follows matchers/.
abstract class ReviewRuleWords : DefaultTask() {
    @get:InputDirectory
    abstract val rules: DirectoryProperty

    @get:OutputDirectory
    abstract val outDir: DirectoryProperty

    @TaskAction
    fun run() {
        val textKeys = setOf(
            "hasText", "hasTextCaseSensitive", "hasTextContaining", "hasTextStartsWith", "hasAnyText", "hasAnyTextStartsWith",
            "hasPrecedingSiblingText", "allTextContains", "allTextContainsAll", "allTextContainsAny", "anyFieldContains",
            "hasDesc", "hasDescContaining", "titleContains", "titleEquals", "keepPrefix", "keepExact", "stripPrefix", "stripPrefixes",
            "textAfterLabel", "then", "else", "id", "platform_id",
        )
        val letters = Regex("\\p{L}+")
        val words = sortedSetOf<String>()
        fun add(value: String) {
            letters.findAll(Normalizer.normalize(value, Normalizer.Form.NFC)).forEach { run ->
                val word = run.value.lowercase(Locale.ROOT)
                if (word.length > 1) words += word
            }
        }
        // The strings of the keys that hold on-screen text (and rule / platform ids, for the brand words), never a
        // comment or a regex: a comment may quote an example name. An iterative walk, so no recursion over a large file.
        fun walk(root: Any?) {
            val pending = ArrayDeque<Pair<String?, Any?>>().apply { addLast(null to root) }
            while (pending.isNotEmpty()) {
                val (key, node) = pending.removeLast()
                when (node) {
                    is String -> if (key in textKeys) add(node)
                    is Map<*, *> -> node.forEach { (k, v) -> pending.addLast(k.toString() to v) }
                    is List<*> -> node.forEach { pending.addLast(key to it) }
                    else -> Unit
                }
            }
        }
        val files = rules.get().dir("rules").asFile.listFiles { f -> f.isFile && f.extension == "json" }.orEmpty()
        files.forEach { file -> walk(groovy.json.JsonSlurper().parse(file, "UTF-8")) }
        if (files.isEmpty() || words.isEmpty()) throw GradleException("reviewRuleWords found no rule words in ${rules.get()}")
        val out = outDir.get().dir("census").asFile
        out.deleteRecursively()
        out.mkdirs()
        File(out, "review-rule-words.txt").writeText(
            "# Generated by :core:pipeline:reviewRuleWords from the bundled rules (#1626). Do not edit.\n" +
                words.joinToString("\n", postfix = "\n"),
            Charsets.UTF_8,
        )
    }
}

val reviewRuleWords = tasks.register<ReviewRuleWords>("reviewRuleWords") {
    group = "matchers"
    description = "Collect the bundled rules' words as the screen review's chrome allow-list."
    rules.set(importMatchersRules.flatMap { it.outDir })
}

// Unit-test path (#1053): this module's own tests read the generated rules off the filesystem —
// RuleCorpusCompileBudgetTest compiles every shipped pattern through RegexSafety, whose caps and
// class translation are `internal` and so can only be exercised from inside this module. JVM unit
// tests do NOT run AGP asset merge, so the import task has to be an explicit predecessor or the
// generated dir is absent on a clean `:core:pipeline:testDebugUnitTest` (the `:app` build file
// carries the same wiring for the same reason).
tasks.withType<Test>().configureEach {
    dependsOn(importMatchersRules)
    // #1712: the whole-corpus readers read the full test corpus (baseline + unbound).
    dependsOn(rulesTestCorpus)
}

// APK path: register the generated dir as an assets source for every variant so
// AGP merges rules/*.json into the APK and orders the import task before merge.
androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(
            importMatchersRules,
            ImportMatchersRules::outDir,
        )
        // #1626: the rules' words ride as a Java resource beside census/review-common-words.txt.
        variant.sources.resources?.addGeneratedSourceDirectory(
            reviewRuleWords,
            ReviewRuleWords::outDir,
        )
    }
}

// #640: the test-only gig.log rules pin (root `feedTestPins`, see the root build file) goes first on the unit-test
// classpath, ahead of feed-contract's shipped pin file. Prepended at execution so AGP's own classpath wiring stays as is.
val feedTestPins = files(rootProject.layout.buildDirectory.dir("feed-test-pins"))
tasks.withType<Test>().configureEach {
    dependsOn(":feedTestPins")
    doFirst { classpath = feedTestPins + classpath }
}
