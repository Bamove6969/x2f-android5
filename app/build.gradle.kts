plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

// Stage-2 native Monero (core/escrow/NativeMoneroWalletEngine.kt, app/src/main/cpp/).
// Off by default: the default assembleDebug and CI never configure CMake and need no NDK.
// Enable with -Px2f.nativeMonero=true (optionally -Px2f.ndkVersion=<version>, -Px2f.moneroDir=<monero build>).
val nativeMoneroEnabled: Boolean =
    providers.gradleProperty("x2f.nativeMonero").orNull?.toBoolean() ?: false
val nativeMoneroAbis = listOf("arm64-v8a", "armeabi-v7a", "x86_64")

// Live trade room pins (core/state/LiveTradeRoomFactory.kt): the moderation Ed25519 key and X2F's fee and
// payroll wallets come from the build, never from the API (web: VITE_MOD_SIGNING_PUBLIC, VITE_FEE_WALLET,
// VITE_PAYROLL_WALLET). Empty by default: the live room then refuses every ruling and payout (fail closed).
fun x2fBuildString(name: String, pattern: Regex = Regex("^[0-9A-Za-z]*$")): String {
    val v = providers.gradleProperty(name).orNull?.trim().orEmpty()
    require(v.isEmpty() || pattern.matches(v)) { "$name must match ${pattern.pattern} (or be empty)" }
    return "\"$v\""
}

android {
    namespace = "com.x2f.demo"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.x2f.demo"
        minSdk = 26
        targetSdk = 35
        versionCode = 4
        versionName = "0.5.0-alpha"

        buildConfigField("String", "X2F_MOD_SIGNING_PUBLIC", x2fBuildString("x2f.modSigningPublic", Regex("^[0-9a-f]{64}$")))
        buildConfigField("String", "X2F_FEE_WALLET", x2fBuildString("x2f.feeWallet"))
        buildConfigField("String", "X2F_PAYROLL_WALLET", x2fBuildString("x2f.payrollWallet"))
        // The escrow relay (web VITE_RELAY_URL): wss:// only. Empty: no live escrow party runs (fail closed).
        buildConfigField("String", "X2F_RELAY_URL", x2fBuildString("x2f.relayUrl", Regex("^(wss://[A-Za-z0-9.-]+(:[0-9]{1,5})?(/[A-Za-z0-9._/-]*)?)?$")))
        // X2F's node proxy (web VITE_NODE_PROXY_URL): a bare origin, the only Monero daemon the escrow wallets use:
        // https, or http only to `localhost` or a canonical 127.0.0.0/8 literal (a typo such as http:// to another host
        // fails the build). The app checks it again (EscrowDaemonConfig: also no .onion, no user info, port 1-65535).
        // Empty: no escrow party.
        buildConfigField(
            "String",
            "X2F_NODE_PROXY_URL",
            x2fBuildString(
                "x2f.nodeProxyUrl",
                Regex("^((https://[A-Za-z0-9.-]+|http://(localhost|127(\\.(25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])){3}))(:[0-9]{1,5})?/?)?$"),
            ),
        )
        // The Monero network (web VITE_MONERO_NETWORK): mainnet or stagenet. Empty: no escrow party.
        buildConfigField("String", "X2F_MONERO_NETWORK", x2fBuildString("x2f.moneroNetwork", Regex("^(mainnet|stagenet)?$")))

        if (nativeMoneroEnabled) {
            ndk {
                abiFilters += nativeMoneroAbis
            }
            externalNativeBuild {
                cmake {
                    arguments += "-DANDROID_STL=c++_shared"
                    // A monero v0.18.5.1 Android build to link wallet2 (app/src/main/cpp/README.md); without it
                    // the library answers NOT_BUILT to every wallet call.
                    providers.gradleProperty("x2f.moneroDir").orNull?.let { arguments += "-DX2F_MONERO_DIR=$it" }
                }
            }
        }
    }

    if (nativeMoneroEnabled) {
        providers.gradleProperty("x2f.ndkVersion").orNull?.let { ndkVersion = it }
        externalNativeBuild {
            cmake {
                path = file("src/main/cpp/CMakeLists.txt")
                version = "3.22.1"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        resources {
            // bcprov, bcutil and bcpg each carry the same multi-release OSGi manifest; none is read at run time.
            excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.10.01")
    implementation(composeBom)
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.6")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.6")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")

    // Fold posture (hinge position, tabletop) for ui/components/AdaptiveTwoPane.kt
    implementation("androidx.window:window:1.3.0")

    // Passkeys: Credential Manager (+ Play services provider for API < 34) for core/auth/AndroidCredentialPasskeyAuthenticator.kt
    implementation("androidx.credentials:credentials:1.3.0")
    implementation("androidx.credentials:credentials-play-services-auth:1.3.0")

    // Coroutines & Kotlinx Serialization
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")

    // Trade chat envelope v2 (core/crypto/ChatSodium.kt): Ed25519, X25519, BLAKE2b, ChaCha20/XSalsa20,
    // Poly1305 from Bouncy Castle's lightweight API only (no JCA provider is registered). Pure Java, so
    // the same code runs on the device and in plain JVM unit tests. 1.79: Ed25519 verify fix CVE-2024-30172.
    implementation("org.bouncycastle:bcprov-jdk18on:1.79")

    // Escrow-key backup (core/escrow/EscrowBackup.kt, web apps/web/src/escrow/backup.ts): OpenPGP public-key
    // encryption to the user's pinned key, through Bouncy Castle's lightweight Bc* OpenPGP API only (no JCA provider
    // registered), the same release as bcprov above.
    implementation("org.bouncycastle:bcpg-jdk18on:1.79")
    // The seller's funding QR code (ui/screens/SellerFundQr.kt): ZXing core's QR encoder only (Apache-2.0, pure Java,
    // no GMS / ML Kit, no Android UI module). The web uses qrcode-generator the same way (level M, smallest version).
    implementation("com.google.zxing:core:3.5.3")

    // Ktor HTTP Client (OkHttp engine) for @x2f/api
    val ktorVersion = "2.3.12"
    implementation("io.ktor:ktor-client-core:$ktorVersion")
    implementation("io.ktor:ktor-client-okhttp:$ktorVersion")
    implementation("io.ktor:ktor-client-content-negotiation:$ktorVersion")
    implementation("io.ktor:ktor-serialization-kotlinx-json:$ktorVersion")

    debugImplementation("androidx.compose.ui:ui-tooling")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation("io.ktor:ktor-client-mock:$ktorVersion")
}

// Opt-in: run the JVM unit tests against a HOST build of libx2f_monero.so linked with wallet2
// (app/src/main/cpp/README.md, "Host wallet2 test"). Wallet2JniSessionTest then runs; without it, it is skipped.
providers.gradleProperty("x2f.nativeTestLibDir").orNull?.let { dir ->
    tasks.withType<Test>().configureEach {
        systemProperty("java.library.path", dir)
        systemProperty("x2f.nativeTestLibDir", dir)
    }
}

// Opt-in, with x2f.nativeTestLibDir: a monerod --regtest RPC address (http://127.0.0.1:<port>) that the settlement test
// (Wallet2JniSettleTest) mines on and broadcasts to. Without it that test is skipped.
providers.gradleProperty("x2f.regtestDaemon").orNull?.let { uri ->
    tasks.withType<Test>().configureEach {
        systemProperty("x2f.regtestDaemon", uri)
    }
}
