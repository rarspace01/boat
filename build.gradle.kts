import org.gradle.api.tasks.testing.Test
import org.gradle.jvm.toolchain.JavaLanguageVersion
import java.util.Date
import java.util.Properties

plugins {
    java
    kotlin("jvm") version "2.5.0"
    kotlin("plugin.spring") version "2.5.0"
    id("eclipse")
    jacoco
    id("idea")
    id("org.springframework.boot") version "4.2.0"
    id("io.spring.dependency-management") version "1.1.7"
    id("com.github.kt3k.coveralls") version "2.12.2"
    id("com.palantir.git-version") version "5.2.0"
}

repositories {
    // mirror first, Gradle doesn't fall back to the next repository on errors like HTTP 429 (see settings.gradle)
    maven {
        name = "googleMavenCentralMirror"
        url = uri("https://maven-central.storage-download.googleapis.com/maven2/")
    }
    mavenCentral()
}

val springBootVersion = "4.2.1"
val kotlinVersion = "2.5.0"

dependencies {
    // tag::jetty[]
    implementation("org.springframework.boot:spring-boot-starter-web:$springBootVersion") {
        // exclude(module = "spring-boot-starter-tomcat")
    }
    //implementation("org.springframework.boot:spring-boot-starter-jetty:$springBootVersion")
    // end::jetty[]

    implementation("org.jsoup:jsoup:1.24.1")
    implementation("org.jetbrains.kotlinx:kotlinx-html-jvm:0.12.0")
    implementation("com.google.code.gson:gson:2.15.0")

    implementation("org.springframework.boot:spring-boot-starter-data-mongodb:$springBootVersion")
    implementation("org.springframework.boot:spring-boot-starter-security:$springBootVersion")
    implementation("com.github.ben-manes.caffeine:caffeine:3.3.1")
    implementation("commons-codec:commons-codec:1.23.0")
    implementation("io.github.resilience4j:resilience4j-ratelimiter:2.4.0")
    implementation("io.github.resilience4j:resilience4j-circuitbreaker:2.4.0")

    runtimeOnly("org.springframework.boot:spring-boot-properties-migrator")

    testImplementation("io.mockk:mockk:1.14.13")
    testImplementation("org.junit.jupiter:junit-jupiter:6.1.3")
    testImplementation("org.springframework.boot:spring-boot-starter-test:$springBootVersion")
    // MongoDB in the test JVM for the Spring tests which run everywhere, Testcontainers for the real one (needs Docker)
    testImplementation("de.bwaldvogel:mongo-java-server:1.47.0")
    testImplementation("org.testcontainers:testcontainers-mongodb")
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")

    implementation("org.jetbrains.kotlin:kotlin-reflect:$kotlinVersion")
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

kotlin {
    jvmToolchain(25)
}

// the version is the latest tag; only CI fetches the tags first (the release tag is pushed during the run), a local
// build uses the tags it has and works offline
val gitVersionProvider = providers.exec {
    commandLine(
        "sh", "-c",
        "if [ -n \"\$CI\" ]; then git fetch --tags --quiet || true; fi; git describe --tags --always --first-parent | tail -1"
    )
}

val gitHashProvider = providers.exec {
    commandLine("git", "rev-parse", "--verify", "--short", "HEAD")
}

// the plain jar (boat-plain.jar) carries no version in its name: the name is known while the build is configured, so a
// version from git there would run git then and make every commit miss the configuration cache. The release is the
// boot jar (boat.jar), its version is in version.properties (createProperties asks git only when it runs).
tasks.jar {
    archiveBaseName.set("boat")
}

tasks.register("createProperties") {
    dependsOn(tasks.processResources)
    val versionProvider = gitVersionProvider.standardOutput.asText
    val hashProvider = gitHashProvider.standardOutput.asText
    val outputDir = layout.buildDirectory.dir("resources/main")

    doLast {
        val versionFile = outputDir.get().file("version.properties").asFile
        versionFile.parentFile.mkdirs()
        versionFile.bufferedWriter().use { w ->
            val p = Properties()
            val version = versionProvider.get().trim()
            val hash = hashProvider.get().trim().take(12)
            p["version"] = "$version-$hash-${Date()}"
            println("Version:${p["version"]}")
            p.store(w, null)
        }
    }
}

tasks.classes {
    dependsOn("createProperties")
}

// version.properties carries the build time, it would change the test classpath of every build and the tests could
// never come from the build cache
normalization {
    runtimeClasspath {
        ignore("version.properties")
    }
}

// Java takes the encoding of file names from the locale, with none (POSIX, e.g. in containers or CI) names like
// "Lúro" or "²" can't be written. Only the test JVMs get it, the app runs with the locale of its environment.
tasks.withType<Test>().configureEach {
    environment("LC_ALL", "C.UTF-8")
}

// the tests which start the whole application (boat.app) or use MongoDB (boat.repositories), they run in a task of their
// own next to the unit tests (the configuration cache runs the two at the same time)
val integrationTestPackages = listOf("boat.app.*", "boat.repositories.*")

/** What the offline tests share: the dummy settings, no live tests, the log of failures only. */
fun Test.offlineTests() {
    // tests tagged "live" need the internet (search engines, TMDB, TVDB, trackers) and run with ./gradlew liveTest
    useJUnitPlatform {
        excludeTags("live")
    }
    // the dummy settings of the offline tests, a boat.cfg of the developer is not used (environment variables still win)
    systemProperty("boat.config", file("src/test/resources/boat.test.cfg").absolutePath)
    // native access: JNA of Testcontainers (boat.repositories.MongoDbRepositoryTest)
    jvmArgs("-XX:+EnableDynamicAgentLoading", "-Xshare:off", "--sun-misc-unsafe-memory-access=allow", "--enable-native-access=ALL-UNNAMED")
    // only failures, with the whole stack trace; the output of every test is in build/reports/tests (CI uploads it
    // when the build fails)
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

tasks.test {
    offlineTests()
    filter {
        integrationTestPackages.forEach { excludeTestsMatching(it) }
    }
    // the test classes share no files (temporary directories, ephemeral ports), each fork is its own JVM
    maxParallelForks = (Runtime.getRuntime().availableProcessors() / 2).coerceAtLeast(1)
}

val integrationTest = tasks.register<Test>("integrationTest") {
    description = "Runs the tests which start the whole application offline and those which use MongoDB (a real one needs Docker)."
    group = "verification"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    offlineTests()
    filter {
        integrationTestPackages.forEach { includeTestsMatching(it) }
    }
    // one JVM: the classes of boat.app share the started application
}

tasks.check {
    dependsOn(integrationTest)
}

// coverage of the offline tests: ./gradlew check jacocoTestReport, the report is in build/reports/jacoco/test (the xml
// one is what the coveralls plugin reads)
jacoco {
    toolVersion = "0.8.14"
}

tasks.jacocoTestReport {
    dependsOn(tasks.test, integrationTest)
    executionData(tasks.test.get(), integrationTest.get())
    reports {
        xml.required = true
        html.required = true
    }
}

val liveTest = tasks.register<Test>("liveTest") {
    description = "Runs the tests which talk to the real search engines, metadata services and trackers."
    group = "verification"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform {
        includeTags("live")
    }
    jvmArgs("-XX:+EnableDynamicAgentLoading", "-Xshare:off", "--sun-misc-unsafe-memory-access=allow")
    // with the whole failure: the log of the workflow is all there is of a run, e.g. the error a hoster answered
    testLogging {
        events("started", "passed", "skipped", "failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
    shouldRunAfter(tasks.test, integrationTest)
}

tasks.wrapper {
    distributionType = Wrapper.DistributionType.ALL
}
