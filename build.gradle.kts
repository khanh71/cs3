import com.android.build.gradle.BaseExtension
import com.lagradost.cloudstream3.gradle.CloudstreamExtension
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile

buildscript {
    repositories {
        google()
        // Google Cloud official mirror of Maven Central: avoids HTTP 429 rate limits on shared GitHub Actions IPs
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        maven("https://jitpack.io")
    }

    dependencies {
        // R8/D8 8.13.25 understands Kotlin 2.3 metadata (eliminating 260k+ lines of D8 metadata stack traces on CI)
        classpath("com.android.tools:r8:8.13.25")
        classpath("com.android.tools.build:gradle:8.7.3")
        // Pin to verified JitPack commit 81b1d424d2 because upstream -SNAPSHOT (32895aedb6) fails to build on JitPack
        classpath("com.github.recloudstream:gradle:81b1d424d2")
        classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.3.0")
    }
}

allprojects {
    repositories {
        google()
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        maven("https://jitpack.io")
    }
}

fun Project.cloudstream(configuration: CloudstreamExtension.() -> Unit) =
    extensions.getByName<CloudstreamExtension>("cloudstream").configuration()

fun Project.android(configuration: BaseExtension.() -> Unit) =
    extensions.getByName<BaseExtension>("android").configuration()

subprojects {
    apply(plugin = "com.android.library")
    apply(plugin = "kotlin-android")
    apply(plugin = "com.lagradost.cloudstream3.gradle")

    cloudstream {
        setRepo(System.getenv("GITHUB_REPOSITORY") ?: "khanh71/cs3")
    }

    android {
        namespace = "com.lotusstream"

        sourceSets {
            getByName("main") {
                java.srcDir(rootProject.file("shared/src/main/kotlin"))
            }
        }

        defaultConfig {
            minSdk = 21
            compileSdkVersion(35)
            targetSdk = 35
        }

        compileOptions {
            sourceCompatibility = JavaVersion.VERSION_1_8
            targetCompatibility = JavaVersion.VERSION_1_8
        }

        testOptions {
            unitTests.isReturnDefaultValues = true
        }

        tasks.withType<KotlinJvmCompile> {
            compilerOptions {
                jvmTarget.set(JvmTarget.JVM_1_8)
                freeCompilerArgs.addAll(
                    "-Xno-call-assertions",
                    "-Xno-param-assertions",
                    "-Xno-receiver-assertions",
                    "-Xannotation-default-target=param-property"
                )
            }
        }
    }

    dependencies {
        val cloudstream by configurations
        val compileOnly by configurations
        val implementation by configurations
        val testImplementation by configurations

        cloudstream("com.lagradost:cloudstream3:pre-release")

        // Compile against Coil 3 and AndroidX Fragment/Lifecycle/ViewBinding APIs already bundled in Cloudstream host APK classloader
        compileOnly("io.coil-kt.coil3:coil:3.0.4")
        compileOnly("androidx.fragment:fragment-ktx:1.8.5")
        compileOnly("androidx.lifecycle:lifecycle-livedata:2.8.7")
        compileOnly("androidx.databinding:viewbinding:8.7.3")

        implementation(kotlin("stdlib"))
        implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.8.0")
        implementation("com.github.Blatzar:NiceHttp:0.4.11")
        implementation("org.jsoup:jsoup:1.18.3")
        // Do not bump Jackson above 2.13.1 for Cloudstream Android runtime compatibility
        implementation("com.fasterxml.jackson.module:jackson-module-kotlin:2.13.1")

        testImplementation("junit:junit:4.13.2")
        testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.0")
        testImplementation("org.mozilla:rhino:1.7.15")
        testImplementation("io.coil-kt.coil3:coil:3.0.4")
        testImplementation("androidx.fragment:fragment-ktx:1.8.5")
        testImplementation("androidx.lifecycle:lifecycle-livedata:2.8.7")
        testImplementation("androidx.databinding:viewbinding:8.7.3")
        testImplementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
        testImplementation("dev.whyoleg.cryptography:cryptography-core:0.6.0")
        testImplementation("dev.whyoleg.cryptography:cryptography-provider-jdk:0.6.0")
    }

    afterEvaluate {
        extensions.findByType(CloudstreamExtension::class.java)?.apkinfo?.jarFile?.let { jar ->
            dependencies.add("testImplementation", files(jar))
        }
    }
}

tasks.register<Delete>("clean") {
    delete(rootProject.layout.buildDirectory)
}

