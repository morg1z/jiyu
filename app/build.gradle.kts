import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
    id("com.google.dagger.hilt.android")
    id("org.jetbrains.kotlin.plugin.serialization")
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

val localProps = Properties()
rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use(localProps::load)

// Firebase (Crashlytics) je volitelný a zdarma — aplikuje se jen tehdy, když
// existuje app/google-services.json (stažený z console.firebase.google.com).
// Bez toho souboru appka jede úplně normálně dál, jen bez crash reportingu.
// Soubor NENÍ v gitu (viz .gitignore).
val googleServicesFile = file("google-services.json")
val firebaseEnabled = googleServicesFile.exists()

if (firebaseEnabled) {
    apply(plugin = "com.google.gms.google-services")
    apply(plugin = "com.google.firebase.crashlytics")
}

android {
    namespace = "com.haise.jiyu"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.haise.jiyu"
        // Android 9+ (API 28): PackageInfo.signingInfo and BiometricPrompt are native;
        // older RuntimeShader comment was obsolete (no RuntimeShader remains in repo).
        minSdk = 28
        targetSdk = 36
        versionCode = 138
        versionName = "2.0.8"
        buildConfigField("String", "SUPABASE_URL", "\"${localProps["SUPABASE_URL"] ?: "https://placeholder.supabase.co"}\"")
        buildConfigField("String", "SUPABASE_ANON_KEY", "\"${localProps["SUPABASE_ANON_KEY"] ?: "placeholder-anon-key"}\"")
        buildConfigField("String", "GOOGLE_CLIENT_ID", "\"${localProps["GOOGLE_CLIENT_ID"] ?: "placeholder.apps.googleusercontent.com"}\"")
        buildConfigField("Boolean", "FIREBASE_ENABLED", "$firebaseEnabled")
        buildConfigField("String", "MAL_CLIENT_ID", "\"${localProps["MAL_CLIENT_ID"] ?: ""}\"")
        buildConfigField("String", "ANILIST_CLIENT_ID", "\"${localProps["ANILIST_CLIENT_ID"] ?: ""}\"")
        buildConfigField("String", "COMICK_CLIENT_ID", "\"${localProps["COMICK_CLIENT_ID"] ?: ""}\"")

        // Bez tohohle se androidTest NESPUSTI - pouzil by se zastaraly vychozi runner, ktery
        // AndroidX testy neumi, a existujici testy tak byly cele mesice mrtve. Vlastni runner
        // (ne primo AndroidJUnitRunner) je nutny kvuli @HiltAndroidTest, viz HiltTestRunner.
        testInstrumentationRunner = "com.haise.jiyu.HiltTestRunner"

    }

    // Rust native core (experimental/rust-native-core) - .so se sklada z cargo buildu
    // (viz task buildRustCore) do build/rust/jniLibs, nic se nekomituje do gitu.
    sourceSets {
        named("main") {
            jniLibs.srcDir("$buildDir/rust/jniLibs")
        }
    }

    // Vlastni release klic (od v1.2.29) - do tohoto data se release podepisoval defaultnim
    // DEBUG klicem (stejny na kazde instalaci Android Studia na svete), protoze prechod na
    // vlastni klic si vynuti jednorazovou rucni odinstalaci/instalaci appky. Ta cena uz byla
    // zaplacena (viz CHANGELOG v1.2.29); dal uz kazdy update nese realnou zaruku podpisu.
    // Klic (release.keystore.jks) a jeho heslo NEJSOU v gitu (viz .gitignore/local.properties*),
    // zalohovane mimo repo - jejich ztrata by znamenala uplne stejny problem znovu.
    val releaseKeystorePath = localProps["RELEASE_KEYSTORE_PATH"] as String?
    val releaseKeystoreFile = releaseKeystorePath?.let { rootProject.file(it) }?.takeIf { it.exists() }

    signingConfigs {
        if (releaseKeystoreFile != null) {
            create("release") {
                storeFile = releaseKeystoreFile
                storePassword = localProps["RELEASE_KEYSTORE_PASSWORD"] as String
                keyAlias = localProps["RELEASE_KEY_ALIAS"] as String
                // PKCS12 keystory (vychozi format noveho keytool) nema oddelene store/key
                // heslo - pri generovani klice keytool druhou hodnotu tise ignoruje.
                keyPassword = localProps["RELEASE_KEYSTORE_PASSWORD"] as String
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            // Bez release.keystore.jks (cerstvy git clone bez local.properties) spadne na
            // DEBUG klic, aby ./gradlew assembleRelease porad slo spustit - jen vysledny APK
            // pak neni ten, ktery appka skutecne distribuuje (tak ho sestavuje i CI job release-build).
            signingConfig = if (releaseKeystoreFile != null) signingConfigs.getByName("release") else signingConfigs.getByName("debug")
            ndk {
                // JIYU-43: release balik sideloaduje osobne uzivatel na vlastni telefon -
                // vsechny moderni telefony (vcetne ciloveho Samsungu) jsou arm64-v8a.
                // x86/x86_64 je ciste emulatorove ABI (~100 MB nativnich libek v baliku,
                // viz mereni v trackeru) a armeabi-v7a legacy 32bit (~31 MB) - oboji v
                // release zbytecne. Debug zachovava vsechna ABI kvuli x86_64 emulatoru.
                abiFilters += listOf("arm64-v8a")
            }
        }
        debug {
            isMinifyEnabled = false
            // Debug bezi jako separatni balicek "com.haise.jiyu.debug" vedle release
            // buildu na telefonu - testovaci instalace nemaze knihovnu/progress
            // produkcni appky (INSTALL_FAILED_UPDATE_INCOMPATIBLE kvuli jinemu klici).
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
            // Pozn.: debug buildy schvalne ZUSTAVAJI na debug klici - vyvojarsky telefon
            // ma appku nainstalovanou s nim a Android odmicha jakykoliv cross-signature
            // update (i "pm uninstall -k" si podpis pamatuje). Dusledek: in-app update
            // z GitHub release APK na debug nainstalovanou appku nemuze fungovat -
            // k tomu by musela byt jednorazove cista odinstalace s release podpisem.
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    // Bez tohohle se .onnx assety v APK deflate-komprimuji - AssetManager by je pak musel
    // před čtením plně dekomprimovat, což je zbytečné navíc u velkých binárních modelů a
    // dělá ensureModelFileFromAsset (viz MangaOcrPipeline) o to pomalejší/pamětově dražší
    // (audit finding Critical #1b). AGP 8+ DSL - `aaptOptions` je starší ekvivalent.
    androidResources {
        noCompress += "onnx"
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            isReturnDefaultValues = true
        }
    }
}

// Od AGP 8.13 je `android.kotlinOptions` zastarale - nastaveni kompilatoru patri sem.
kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        freeCompilerArgs.addAll(
            "-opt-in=androidx.compose.material3.ExperimentalMaterial3Api",
            "-opt-in=androidx.compose.foundation.ExperimentalFoundationApi",
        )
    }
}

dependencies {
    // Core / Compose
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("androidx.activity:activity-compose:1.9.1")
    implementation(platform("androidx.compose:compose-bom:2025.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.navigation:navigation-compose:2.9.8")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.4")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.4")
    // ProcessLifecycleOwner - pro repeatOnLifecycle() v ReaderViewModel (viz session ticker).
    implementation("androidx.lifecycle:lifecycle-process:2.8.4")

    // Hilt (dependency injection)
    implementation("com.google.dagger:hilt-android:2.57.2")
    ksp("com.google.dagger:hilt-android-compiler:2.57.2")
    implementation("androidx.hilt:hilt-navigation-compose:1.2.0")

    // Room (lokální databáze)
    implementation("androidx.room:room-runtime:2.8.4")
    implementation("androidx.room:room-ktx:2.8.4")
    ksp("androidx.room:room-compiler:2.8.4")

    // Síť a parsování
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.squareup.okhttp3:okhttp-dnsoverhttps:4.12.0")
    implementation("org.jsoup:jsoup:1.24.1")
    // Na zařízení org.json dodává Android sám; do JVM unit testů (android.jar tam jsou jen stuby) ho přidáváme zvlášť.
    testImplementation("org.json:json:20240303")
    // JVM varianta onnxruntime pro testy RapidOCR pipeline s realnym modelem (produkce
    // pouziva onnxruntime-android; Java API je sdilene, takze recLinePixels bezi stejne).
    testImplementation("com.microsoft.onnxruntime:onnxruntime:1.22.0")

    // Vlastní ikonová sada (Tabler Icons) - náhrada za generické Material ikony
    implementation("br.com.devsrsouza.compose.icons:tabler-icons:1.1.1")

    // Obrázky
    implementation("io.coil-kt:coil-compose:2.7.0")
    implementation("io.coil-kt:coil-gif:2.7.0")

    // Lottie animace (zdarma, Apache-2.0) - vlastní loading animace ve čtečce
    // (viz res/raw/reader_page_loading.json), místo ručně kresleného Canvas indikátoru.
    implementation("com.airbnb.android:lottie-compose:6.6.2")

    // Stahování na pozadí (offline kapitoly)
    implementation("androidx.work:work-runtime-ktx:2.12.0")
    implementation("androidx.hilt:hilt-work:1.2.0")
    ksp("androidx.hilt:hilt-compiler:1.2.0")

    // Nastavení (DataStore)
    implementation("androidx.datastore:datastore-preferences:1.1.1")

    // Coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    // OCR – ML Kit Text Recognition (funguje offline, bundled model)
    implementation("com.google.mlkit:text-recognition:16.0.1")
    implementation("com.google.mlkit:text-recognition-japanese:16.0.0")
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")
    implementation("com.google.mlkit:text-recognition-korean:16.0.1")

    // ONNX Runtime — spouští natrénované YOLOv8 modely (detekce/segmentace bublin, viz
    // BubbleBoxDetector/BubbleMaskSegmenter) přímo na zařízení, žádné API/server.
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.22.0")

    // Supabase — cloud sync + auth. POZOR: komentář "2.0.3 je poslední verze s Kotlin 1.9.x"
    // byl zastaralý - projekt je dávno na Kotlinu 2.2.21 (viz root build.gradle.kts), takže
    // původní důvod přišpendlení už neplatí. I tak zůstává upgrade na 3.x (přejmenování
    // gotrue-kt → auth-kt, breaking changes v Postgrest API) samostatný úkol vyžadující
    // end-to-end otestování login/OAuth/sync na zařízení - viz Jiyu_FULL_AUDIT.md sekce 14.
    implementation("io.github.jan-tennert.supabase:postgrest-kt:2.0.3")
    implementation("io.github.jan-tennert.supabase:gotrue-kt:2.0.3")
    implementation("io.ktor:ktor-client-okhttp:2.3.9")

    // Google Sign-In via Credential Manager
    implementation("androidx.credentials:credentials:1.3.0")
    implementation("androidx.credentials:credentials-play-services-auth:1.3.0")
    implementation("com.google.android.libraries.identity.googleid:googleid:1.1.1")

    // Kotlinx serialization — pro Supabase DTOs
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")

    // QR kód generování (bez Activity, pure Java)
    implementation("com.google.zxing:core:3.5.3")

    // AppCompat — potřebné pro AppCompatDelegate.setApplicationLocales()
    implementation("androidx.appcompat:appcompat:1.7.0")

    // Window / FoldingFeature — adaptive NavigationRail, two-pane, and foldable double-page
    implementation("androidx.window:window:1.3.0")

    // BiometricPrompt — odemykání zámku aplikace (otisk prstu / obličej)
    implementation("androidx.biometric:biometric:1.1.0")

    // ML Kit on-device language identification + translation (záloha bez API klíče)
    implementation("com.google.mlkit:language-id:17.0.6")
    implementation("com.google.mlkit:translate:17.0.3")

    // Jetpack Security — šifrované úložiště pro tracker tokeny/hesla (MAL/Kitsu/MangaUpdates).
    // Dlouho existovala jen jako alpha (a byl tu komentář, že to tak nejspíš zůstane), ale
    // 1.1.0 stable mezitím vyšla. API je stejné, žádná úprava kódu nebyla potřeba.
    implementation("androidx.security:security-crypto:1.1.0")

    // DocumentFile — zápis do uživatelem vybrané SAF složky (např. lokálně synchronizovaná Google Drive/Dropbox složka)
    implementation("androidx.documentfile:documentfile:1.1.0")

    // App Widget (Glance — Compose-based home screen widget)
    implementation("androidx.glance:glance-appwidget:1.1.1")
    implementation("androidx.glance:glance-material3:1.1.1")

    // Firebase Crashlytics + Analytics (zdarma) — knihovny se přidávají vždy,
    // ale reálně se inicializují (viz JiyuApp) jen když je FIREBASE_ENABLED.
    implementation(platform("com.google.firebase:firebase-bom:33.1.0"))
    implementation("com.google.firebase:firebase-crashlytics")
    implementation("com.google.firebase:firebase-analytics")

    testImplementation("junit:junit:4.13.2")
    testImplementation("androidx.room:room-testing:2.8.4")
    testImplementation("androidx.test:core:1.6.1")
    testImplementation("androidx.test.ext:junit:1.2.1")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    testImplementation("androidx.test.espresso:espresso-core:3.7.0")
    testImplementation("org.robolectric:robolectric:4.16.1")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("androidx.work:work-testing:2.9.1")
    // ViewModely zavisi na konkretnich (final) tridach repozitaru bez rozhrani, takze
    // rucne psane fake implementace nejdou - mockk umi finalni Kotlin tridy zastoupit.
    // Jen pro testy, do APK se nedostane.
    testImplementation("io.mockk:mockk:1.13.11")
    androidTestImplementation(platform("androidx.compose:compose-bom:2025.12.01"))
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
    androidTestImplementation("androidx.navigation:navigation-testing:2.9.8")
    androidTestImplementation("com.google.dagger:hilt-android-testing:2.57.2")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:rules:1.6.1")
    kspAndroidTest("com.google.dagger:hilt-android-compiler:2.57.2")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}

// forkEvery = 1: bez tohohle Gradle defaultne pousti VSECHNY testovaci tridy v JEDNE sdilene
// JVM za sebou. Kdyz nejaky test (kdekoli v cele sade) necha uniknout nezachycenou vyjimku z
// korutiny (napr. viewModelScope.launch, ktery test nestihl/nemusel plne odcerpat pred koncem),
// kotlinx-coroutines-test ji nahlasi az u DALSIHO testu, ktery zavola runTest - projevuje se to
// jako "UncaughtExceptionsBeforeTest" u naprosto nesouvisejiciho testu, pokazde jineho, podle
// toho, kdo zrovna bezel jako dalsi ve sdilene JVM (nahlaseno - GlobalSearchViewModelTest a
// SleepTimerManagerTest obe padaly na tenhle presne pribeh, prestoze samy o sobe v izolaci
// vzdy prosly). Kazda testovaci trida ve vlastni cerstve JVM tenhle cely druh mezitridove
// kontaminace odstrani, za cenu o neco delsiho behu cele sady (vic startu JVM).
tasks.withType<Test>().configureEach {
    forkEvery = 1
    // Živý test zdrojů (LiveSourceSmokeTest) chodí proti skutečným webům, proto ho běžná sada přeskočí;
    // zapíná ho `-Djiyu.live=true` (viz .github/workflows/live-sources.yml). Bez předání do testovací JVM by ho
    // Gradle nikdy nezapnul.
    systemProperty("jiyu.live", System.getProperty("jiyu.live") ?: "false")
    systemProperty("jiyu.live.filter", System.getProperty("jiyu.live.filter") ?: "")
    // MaskHarnessTest iterace: seznam jobu "rgb,tag;rgb,tag" - bez predani by ho
    // testovaci JVM nevidela a harness bezel jen nad defaultnim credits cropem.
    System.getProperty("maskharness.jobs")?.let { systemProperty("maskharness.jobs", it) }
    System.getProperty("maskdebug")?.let { systemProperty("maskdebug", it) }
}


// Modely ONNX jsou dodávány on-demand z pinovaného GitHub Release (onnx-models-v1) s ověřením
// přesné velikosti i SHA-256 v OnnxModelManager.kt. Task hlídá, že:
//  1) slovník `manga_ocr_vocab.txt` a `NOTICE.md` zůstaly v assets,
//  2) žádný `.onnx` se omylem znovu nepřibalil do APK (~291 MB bloat),
//  3) všech 6 modelů má v OnnxModelManager.kt platný SHA-256 pin (64 hex znaků).
val verifyBundledModels = tasks.register("verifyBundledModels") {
    group = "verification"
    description = "Overi integritu on-demand ONNX konfigurace (zadne .onnx v assets, vocab + NOTICE + SHA-256 piny)"
    val modelsDir = layout.projectDirectory.dir("src/main/assets/models").asFile
    val managerFile = layout.projectDirectory.file("src/main/kotlin/com/haise/jiyu/translate/OnnxModelManager.kt").asFile
    val requiredModels = listOf(
        "bubble_mask_segmenter.onnx",
        "comic_bubble_detector.onnx",
        "manga_ocr_decoder_init.onnx",
        "manga_ocr_decoder_step.onnx",
        "manga_ocr_encoder.onnx",
        "migan_inpaint.onnx",
    )
    val requiredSupportAssets = listOf("manga_ocr_vocab.txt", "NOTICE.md")
    doLast {
        val missingSupport = requiredSupportAssets.filter { !File(modelsDir, it).isFile }
        if (missingSupport.isNotEmpty()) {
            throw GradleException("Missing model support assets in assets/models: ${missingSupport.joinToString()}")
        }
        val bundledOnnx = modelsDir.listFiles()?.filter { it.extension.equals("onnx", ignoreCase = true) }.orEmpty()
        if (bundledOnnx.isNotEmpty()) {
            throw GradleException(
                "Unexpected bundled .onnx files in assets/models (should be delivered on-demand via OnnxModelManager): " +
                    bundledOnnx.joinToString { it.name }
            )
        }
        if (!managerFile.isFile) {
            throw GradleException("Missing OnnxModelManager.kt")
        }
        val text = managerFile.readText()
        val missingPins = requiredModels.filter { name ->
            !Regex("\"${Regex.escape(name)}\"[\\s\\S]{0,400}?expectedSha256\\s*=\\s*\"[0-9a-f]{64}\"").containsMatchIn(text)
        }
        if (missingPins.isNotEmpty()) {
            throw GradleException("Missing SHA-256 pin(s) in OnnxModelManager.kt for: ${missingPins.joinToString()}")
        }
    }
}
tasks.matching { it.name == "mergeReleaseAssets" }.configureEach { dependsOn(verifyBundledModels) }

// ─── Rust native core (EXPERIMENTAL - docs/native-core/) ─────────────────────
// Kdyz cargo nebo rustup targety chybi, task se preskoci a appka se zkompiluje
// bez native knihovny - BubbleGeometryNative.available=false a vsechno bezi pres
// Kotlin fallback (takze vyvojari/CI bez Rust toolchainu nejsou blokovani).
val rustCoreDir = rootProject.file("native/jiyu-core")
val rustJniLibsDir = file("$buildDir/rust/jniLibs")

// abi -> (rust target triple, NDK clang linker) - minSdk 28 = api28 clang wrapper
val rustAbiMap = mapOf(
    "arm64-v8a" to ("aarch64-linux-android" to "aarch64-linux-android28-clang"),
    "armeabi-v7a" to ("armv7-linux-androideabi" to "armv7a-linux-androideabi28-clang"),
    "x86_64" to ("x86_64-linux-android" to "x86_64-linux-android28-clang"),
)

tasks.register("buildRustCore") {
    group = "build"
    description = "Sestavi Rust native core pro Android ABI pres cargo + NDK clang"
    onlyIf {
        val cargoAvailable = try {
            ProcessBuilder("cargo", "--version").start().waitFor() == 0
        } catch (_: Exception) { false }
        if (!cargoAvailable) {
            logger.warn("buildRustCore: cargo neni na PATH - native core se preskakuje (Kotlin fallback)")
        }
        cargoAvailable && rustCoreDir.exists()
    }
    doLast {
        // AGP ndkDirectory selhava, kdyz NDK neni nainstalovany pres sdkmanager v jeho
        // ocekavane verzi - resolvujeme sami: ANDROID_HOME/ndk/<nejvyssi verze>.
        val sdkDir = System.getenv("ANDROID_HOME")?.let(::File)
            ?: rootProject.file("local.properties").takeIf { it.exists() }?.let { f ->
                Properties().apply { f.inputStream().use(::load) }
                    .getProperty("sdk.dir")?.let(::File)
            }
        val ndkRoot = sdkDir?.let { File(it, "ndk") }
        // BUILD-07: číselné porovnání segmentů verze (aby 28.10.0 vyhrálo nad 28.9.0
        // místo lexikografického řazení řetězců).
        val ndkHome = ndkRoot?.listFiles()?.filter { it.isDirectory }?.maxWithOrNull { a, b ->
            val segA = a.name.split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: -1 }
            val segB = b.name.split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: -1 }
            val len = maxOf(segA.size, segB.size)
            var cmp = 0
            for (i in 0 until len) {
                cmp = segA.getOrElse(i) { 0 }.compareTo(segB.getOrElse(i) { 0 })
                if (cmp != 0) break
            }
            if (cmp != 0) cmp else a.name.compareTo(b.name)
        }
        if (ndkHome == null) {
            logger.warn("buildRustCore: NDK nenalezen pod ${ndkRoot} - native core se preskakuje")
            return@doLast
        }
        val ndkBin = File(ndkHome, "toolchains/llvm/prebuilt/linux-x86_64/bin")
        if (!ndkBin.isDirectory) {
            logger.warn("buildRustCore: NDK llvm bin nenalezen: $ndkBin - preskakuji")
            return@doLast
        }
        // Android targety se instaluji pres `rustup target add` - CI runnery ani vyvojarske
        // stroje je nemusi mit (cargo build pak spadne s E0463 "can't find crate for core").
        // Stejne jako chybejici cargo/NDK/linker je to opportunisticky skip, ne hard fail.
        // Kdyz rustup vubec neni (systemove balickovany rust), build se zkusmo pokusi -
        // target mohl byt nainstalovan jinak.
        val installedTargets = try {
            val p = ProcessBuilder("rustup", "target", "list", "--installed").start()
            if (p.waitFor() == 0) p.inputStream.bufferedReader().readText() else null
        } catch (_: Exception) { null }
        rustAbiMap.forEach { (abi, pair) ->
            val (triple, linker) = pair
            if (installedTargets != null && !installedTargets.lines().any { it.trim() == triple }) {
                logger.warn("buildRustCore: rust target $triple neni nainstalovany (rustup target add $triple) - ABI $abi preskakuji")
                return@forEach
            }
            val linkerPath = File(ndkBin, linker)
            if (!linkerPath.exists()) {
                logger.warn("buildRustCore: linker $linker nenalezen - ABI $abi preskakuji")
                return@forEach
            }
            val linkerEnv = "CARGO_TARGET_" + triple.uppercase().replace('-', '_') + "_LINKER"
            project.exec {
                workingDir = rustCoreDir
                environment(linkerEnv, linkerPath.absolutePath)
                // ar pro cross-targety musi byt llvm-ar z NDK, ne systemovy
                environment("AR", File(ndkBin, "llvm-ar").absolutePath)
                commandLine("cargo", "build", "--release", "--target", triple)
            }
            val so = file("$rustCoreDir/target/$triple/release/libjiyu_core.so")
            check(so.exists()) { "cargo build neprodukoval $so" }
            val outDir = file("$rustJniLibsDir/$abi")
            outDir.mkdirs()
            so.copyTo(file("$outDir/libjiyu_core.so"), overwrite = true)
            println("buildRustCore: $abi -> $outDir/libjiyu_core.so")
        }
    }
}

// .so musi existovat pred zabalenim - jniLibs se mergeuji v process*Resources/merge*JniLibs
tasks.matching { it.name.startsWith("merge") && it.name.endsWith("JniLibs") }.configureEach {
    dependsOn("buildRustCore")
}
tasks.named("preBuild") { dependsOn("buildRustCore") }
