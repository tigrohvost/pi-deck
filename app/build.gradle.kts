import java.security.MessageDigest
import java.nio.ByteBuffer
import java.nio.ByteOrder

plugins {
    id("com.android.application")
}

val releaseStoreFile = providers.environmentVariable("PIDECK_RELEASE_STORE_FILE").orNull
val releaseStorePassword = providers.environmentVariable("PIDECK_RELEASE_STORE_PASSWORD").orNull
val releaseKeyAlias = providers.environmentVariable("PIDECK_RELEASE_KEY_ALIAS").orNull
val releaseKeyPassword = providers.environmentVariable("PIDECK_RELEASE_KEY_PASSWORD").orNull
val productionSigningAvailable = listOf(
    releaseStoreFile,
    releaseStorePassword,
    releaseKeyAlias,
    releaseKeyPassword,
).all { !it.isNullOrBlank() }

android {
    namespace = "dev.pideck.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.pideck.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 49
        versionName = "0.3.0-alpha41"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    signingConfigs {
        if (productionSigningAvailable) {
            create("production") {
                storeFile = file(releaseStoreFile!!)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            // Without injected production credentials Gradle creates an unsigned release APK.
            // A debug key is never silently substituted.
            signingConfig = signingConfigs.findByName("production")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources.excludes += setOf("META-INF/LICENSE*", "META-INF/NOTICE*")
        jniLibs.useLegacyPackaging = true
    }
}

val verifyModelManifest by tasks.registering {
    group = "verification"
    description = "Validates models-v2.json critical schema and immutable metadata"
    val manifestFile = layout.projectDirectory.file("src/main/assets/models-v2.json")
    val schemaFile = rootProject.layout.projectDirectory.file("schemas/models-v2.schema.json")
    inputs.files(manifestFile, schemaFile)
    doLast {
        require(schemaFile.asFile.isFile) { "schemas/models-v2.schema.json is missing" }
        val root = groovy.json.JsonSlurper().parse(manifestFile.asFile) as Map<*, *>
        require(root["schemaVersion"] == 2) { "models-v2 schemaVersion must be 2" }
        val models = root["models"] as? List<*> ?: error("models must be an array")
        require(models.isNotEmpty()) { "models-v2 must not be empty" }
        val ids = mutableSetOf<String>()
        var defaults = 0
        models.forEach { raw ->
            val model = raw as? Map<*, *> ?: error("model entry must be an object")
            val id = model["id"] as? String ?: error("model.id is required")
            require(ids.add(id)) { "duplicate model id: $id" }
            if (model["status"] == "DEFAULT") defaults++
            val source = model["source"] as? Map<*, *> ?: error("$id source is required")
            val artifact = model["artifact"] as? Map<*, *> ?: error("$id artifact is required")
            val license = model["license"] as? Map<*, *> ?: error("$id license is required")
            val runtime = model["runtime"] as? Map<*, *> ?: error("$id runtime is required")
            val agent = model["agent"] as? Map<*, *> ?: error("$id agent is required")
            require(id.length <= 128 && id.matches(Regex("[a-z0-9][a-z0-9._-]+"))) {
                "$id model ID is unsafe"
            }
            require(
                (source["repository"] as? String)
                    ?.matches(Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+")) == true
            ) {
                "$id repository must be owner/name"
            }
            require((source["revision"] as? String)?.matches(Regex("[0-9a-f]{40}")) == true) {
                "$id revision must be an immutable 40-hex commit"
            }
            val tarkh = runtime["serverFlavor"] == "tarkh"
            require(tarkh == (id == "qwen4-tarkh")) { "Tarkh profile and engine differ" }
            if (tarkh) {
                require(artifact["file"] == "Qwen4-35B-A3B-Tarkh-v2-M.tarkh"
                        && artifact["sha256"] == "40df844620a50790f3983e105ff438803292861cb5e63d3a58d6c293631d3993"
                        && (artifact["bytes"] as? Number)?.toLong() == 8_544_550_912L
                        && model["status"] == "CANDIDATE"
                        && (runtime["recommendedContext"] as? Number)?.toInt() == 16384
                        && (runtime["maximumTestedContext"] as? Number)?.toInt() == 65536
                        && (runtime["serverArgs"] as? List<*>)?.isEmpty() == true
                ) { "Unexpected M-Compact profile" }
            } else require(
                (artifact["file"] as? String)
                    ?.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]*\\.gguf")) == true
            ) {
                "$id artifact filename is unsafe"
            }
            require((artifact["sha256"] as? String)?.matches(Regex("[0-9a-f]{64}")) == true) {
                "$id sha256 must be 64 lowercase hex"
            }
            require((artifact["bytes"] as? Number)?.toLong()?.let { it > 0 } == true) {
                "$id bytes must be positive"
            }
            val recommendedContext = (runtime["recommendedContext"] as? Number)?.toLong()
                ?: error("$id recommendedContext must be numeric")
            val maxTokens = (agent["maxTokens"] as? Number)?.toLong()
                ?: error("$id maxTokens must be numeric")
            val serverFlavor = runtime["serverFlavor"] as? String
                ?: error("$id serverFlavor must be a string")
            val expectedRuntimeBuild = when (serverFlavor) {
                "stock" -> "b13159"
                "tarkh" -> "tarkh-2.4.2"
                "nanbeige42" -> "nanbeige42-c6640a1"
                "k2horizon" -> "k2horizon-35999d1-p2"
                "prism" -> "prism-842b188"
                else -> error("$id serverFlavor is not allowlisted")
            }
            require(runtime["minimumLlamaCppVersion"] == expectedRuntimeBuild) {
                "$id minimum runtime does not match serverFlavor"
            }
            require(recommendedContext > 0 && maxTokens > 0 && maxTokens < recommendedContext) {
                "$id maxTokens must fit inside recommendedContext"
            }
            // LicenseRef-LFM-Open-1.0: reviewed 2026-08-07, see docs/model-admission.md.
            require(license["spdx"] in setOf("Apache-2.0", "MIT", "LicenseRef-LFM-Open-1.0")) {
                "$id license is not allowlisted"
            }
            val provenanceStatus = source["provenanceStatus"] as? String
                ?: error("$id provenanceStatus is required")
            require(provenanceStatus in setOf("VERIFIED", "INCOMPLETE")) {
                "$id provenanceStatus is invalid"
            }
            val managedFlags = setOf(
                "-m", "--model", "--alias", "--host", "--port",
                "-c", "--ctx-size", "-np", "--parallel", "-t", "--threads",
                "-C", "--cpu-mask", "-Cb", "--cpu-mask-batch",
                "-tb", "--threads-batch", "-Cr", "--cpu-range", "--cpu-strict",
                "-Crb", "--cpu-range-batch", "--cpu-strict-batch",
                "--jinja", "--reasoning", "--no-warmup", "--temp", "--top-p", "--top-k",
                "--min-p", "--presence-penalty", "--api-key",
                "--spec-type", "--spec-draft", "--spec-draft-n",
                "--spec-draft-n-min", "--spec-draft-n-max",
            )
            val extraArgs = runtime["serverArgs"] as? List<*>
                ?: error("$id serverArgs must be an array")
            require(extraArgs.all { argument ->
                argument is String
                        && '\u0000' !in argument
                        && argument.length <= 512
                        && argument.substringBefore('=') !in managedFlags
            }) {
                "$id serverArgs is unsafe or overrides an app-managed flag"
            }
            if (model["status"] in setOf("DEFAULT", "SUPPORTED")) {
                require(provenanceStatus == "VERIFIED") {
                    "$id cannot be promoted without verified provenance"
                }
                val benchmark = model["benchmark"] as? Map<*, *>
                    ?: error("$id benchmark is required")
                require(benchmark["lastPassedAt"] is String && benchmark["report"] is String) {
                    "$id cannot be promoted without a benchmark report"
                }
            }
        }
        require(defaults <= 1) { "Only one DEFAULT model is allowed" }
    }
}

val verifyPinnedRuntime by tasks.registering {
    group = "verification"
    description = "Rejects floating runtime dependencies in production sources"
    val productionTree = fileTree("src/main") {
        include("**/*.java", "**/*.json", "**/*.py", "**/*.ts", "**/*.md")
    }
    inputs.files(productionTree)
    doLast {
        val offenders = productionTree.files.filter { it.readText().contains("@latest") }
        require(offenders.isEmpty()) {
            "Floating @latest dependency found in: ${offenders.joinToString()}"
        }
    }
}

val verifyBenchmarkSuite by tasks.registering {
    group = "verification"
    description = "Validates the protocol suite-v1 and executable quality suite-v2 contracts"
    val suiteFile = rootProject.layout.projectDirectory.file("benchmarks/suite-v1/tasks.json")
    val qualitySuiteFile = rootProject.layout.projectDirectory.file(
        "benchmarks/suite-v2/tasks.json"
    )
    val reportSchema = rootProject.layout.projectDirectory.file(
        "schemas/benchmark-report.schema.json"
    )
    inputs.files(suiteFile, qualitySuiteFile, reportSchema)
    doLast {
        require(reportSchema.asFile.isFile) { "Benchmark report schema is missing" }
        val root = groovy.json.JsonSlurper().parse(suiteFile.asFile) as Map<*, *>
        require(root["schemaVersion"] == 1 && root["suiteVersion"] == "suite-v1") {
            "Unsupported benchmark suite"
        }
        val tasks = root["tasks"] as? List<*> ?: error("Benchmark tasks must be an array")
        require(tasks.size >= 24) { "At least 24 benchmark tasks are required" }
        val ids = tasks.map { task ->
            val value = task as? Map<*, *> ?: error("Benchmark task must be an object")
            val id = value["id"] as? String ?: error("Benchmark task ID is missing")
            require(id.matches(Regex("T[0-9]{2}"))) { "Invalid benchmark task ID: $id" }
            require(value["prompt"] is String && value["expectedSignals"] is List<*>) {
                "Benchmark task $id is incomplete"
            }
            id
        }
        require(ids.toSet().size == ids.size) { "Duplicate benchmark task ID" }

        val quality = groovy.json.JsonSlurper().parse(qualitySuiteFile.asFile) as Map<*, *>
        require(quality["schemaVersion"] == 1 && quality["suiteVersion"] == "suite-v2") {
            "Unsupported executable quality suite"
        }
        val qualityTasks = quality["tasks"] as? List<*>
            ?: error("Quality benchmark tasks must be an array")
        require(qualityTasks.size >= 10) {
            "At least 10 executable quality tasks are required"
        }
        val qualityIds = qualityTasks.map { task ->
            val value = task as? Map<*, *> ?: error("Quality benchmark task must be an object")
            val id = value["id"] as? String ?: error("Quality benchmark task ID is missing")
            require(id.matches(Regex("Q[0-9]{2}"))) { "Invalid quality task ID: $id" }
            require(
                value["category"] is String
                        && value["prompt"] is String
                        && value["expected"] is Map<*, *>
            ) { "Quality benchmark task $id is incomplete" }
            id
        }
        require(qualityIds.toSet().size == qualityIds.size) {
            "Duplicate quality benchmark task ID"
        }
    }
}

tasks.named("preBuild") {
    dependsOn(
        verifyModelManifest,
        verifyPinnedRuntime,
        verifyBenchmarkSuite,
        "verifyNativeRuntime",
    )
}

tasks.register("verifyNativeRuntime") {
    group = "verification"
    description = "Verifies every bundled Android ELF against the pinned manifest"
    val manifestFile = layout.projectDirectory.file("src/main/assets/native-runtime.json")
    val nativeDirectory = layout.projectDirectory.dir("src/main/jniLibs/arm64-v8a")
    val patchDirectory = rootProject.layout.projectDirectory.dir("third_party/llama.cpp/patches")
    inputs.file(manifestFile)
    inputs.dir(nativeDirectory)
    inputs.dir(patchDirectory)
    inputs.dir(rootProject.layout.projectDirectory.dir("third_party/k2-horizon/patches"))
    inputs.dir(rootProject.layout.projectDirectory.dir("third_party/prism/patches"))
    doLast {
        val root = groovy.json.JsonSlurper().parse(manifestFile.asFile) as Map<*, *>
        require(
            root["schemaVersion"] == 1
                    && root["runtime"] == "llama.cpp"
                    && root["build"] == "b13159"
                    && root["commit"] == "fad91a8eef6b7363a6f45d06579c993158ed5067"
                    && root["sourceArchiveSha256"] ==
                    "9179e4df3e4f584360c4cad75ff0166163f10820ce4a7db2a0a4355c66ff1149"
                    && root["ndkRevision"] == "27.1.12297006"
                    && root["cmakeVersion"] == "3.22.1-g37088a8"
                    && root["patchSet"] == "pideck-repack1"
                    && root["elfPageAlignment"] == 16384
        ) {
            "Unsupported native runtime manifest"
        }
        val expectedPatches = listOf(
            mapOf(
                "name" to "0004-b13159-android-affinity-retry.patch",
                "sha256" to "720b1068527009803739d9116f11d71729f007fd0276e3b49daec854830ff748",
            ),
            mapOf(
                "name" to "0005-b13159-android-persistent-repack-cache.patch",
                "sha256" to "3cc7d8af81c9ac1cabf8f1181d152711726f33cf7b5349aff49bcb021f60e701",
            ),
        )
        require(root["patches"] == expectedPatches) {
            "Native runtime patch metadata is not exactly pinned"
        }
        val patchDigest = MessageDigest.getInstance("SHA-256")
        expectedPatches.forEach { metadata ->
            val patch = patchDirectory.file(metadata.getValue("name")).asFile
            require(patch.isFile) { "Pinned native runtime patch is missing: ${patch.name}" }
            patchDigest.reset()
            val hash = patchDigest.digest(patch.readBytes()).joinToString("") {
                "%02x".format(it.toInt() and 0xff)
            }
            require(hash == metadata.getValue("sha256")) {
                "${patch.name} SHA-256 differs from native-runtime.json"
            }
        }
        val tarkh = mapOf(
            "build" to "tarkh-2.4.2",
            "repository" to "https://github.com/RubenTorney/tarkh.git",
            "commit" to "df0d18bc0749624697911ce4133bbbb0af01cfb6",
            "apkUrl" to "https://github.com/RubenTorney/tarkh/releases/download/v2.4.2/Tarkh-v2.4.2-arm64.apk",
            "apkSha256" to "e1ad5fa808a5eaa1f6c081f6b254967661ed37c497822e5012945fccae22482e",
            "file" to "libquanta_core.so",
            "sha256" to "e215bf7db1b1912fef7811e7fee95cd9071d56452af90e2eb05b4c7bf9c6f720",
            "optimizedFile" to "libquanta_core_i8mm.so",
            "optimizedSha256" to "2e680f9e8249a7afa6f0d476a667e43cf5c5b90430ea168fc1a072b09af9b376",
        )
        require(root["tarkh"] == tarkh) { "Tarkh release metadata is not exactly pinned" }
        val sidecars = root["sidecars"] as? List<*>
            ?: error("native runtime sidecars are missing")
        require(sidecars.size == 3) { "Exactly three pinned native sidecars are required" }
        val nanbeige = sidecars[0] as? Map<*, *>
            ?: error("Nanbeige sidecar metadata must be an object")
        require(
            nanbeige == mapOf(
                "flavor" to "nanbeige42",
                "build" to "nanbeige42-c6640a1",
                "repository" to "https://github.com/Nanbeige/llama.cpp.git",
                "commit" to "c6640a1c0cf7b38df342b67021a3900b04d092e7",
                "ndkRevision" to "28.2.13676358",
                "file" to "libpideck_nanbeige_server.so",
            )
        ) { "Nanbeige sidecar metadata is not exactly pinned" }
        val k2 = sidecars[1] as? Map<*, *> ?: error("K2 sidecar metadata must be an object")
        require(k2 == mapOf(
            "flavor" to "k2horizon",
            "build" to "k2horizon-35999d1-p2",
            "repository" to "https://github.com/MBZUAI-IFM/llama.cpp.git",
            "commit" to "35999d101cf2233fc54f09c3c8d599da7303ce02",
            "ndkRevision" to "28.2.13676358",
            "file" to "libpideck_k2horizon_server.so",
            "optimizedFile" to "libpideck_k2horizon_i8mm_server.so",
            "patchSha256" to "04fe290be17bf608e862471e555320f1b924896cf096fe3e1d4b9073dc7b0d0b",
        )) { "K2 sidecar metadata is not exactly pinned" }
        val k2Patch = rootProject.file("third_party/k2-horizon/patches/0001-request-reasoning-tag.patch")
        val k2Hash = MessageDigest.getInstance("SHA-256").digest(k2Patch.readBytes()).joinToString("") {
            "%02x".format(it.toInt() and 0xff)
        }
        require(k2Hash == k2["patchSha256"]) { "K2 parser patch is not pinned" }
        val prism = sidecars[2] as? Map<*, *> ?: error("Prism sidecar metadata must be an object")
        val prismPatches = listOf(
            mapOf(
                "name" to "0001-cpu-affinity-retry.patch",
                "sha256" to "e7ebe407839b11990497e9531c841fcc68c29d3dcc038ec75689b46b4371e92f",
            ),
            mapOf(
                "name" to "0002-ptq1-two-token-dot-arm.patch",
                "sha256" to "e9bfadef4437e11b320f35aa352128c6010d7be4b988f77ffb90fe9da3b94f1b",
            ),
        )
        require(prism == mapOf(
            "flavor" to "prism",
            "build" to "prism-842b188",
            "repository" to "https://github.com/PrismML-Eng/llama.cpp.git",
            "commit" to "842b1880415d6f508f03b789e5ce70194def7bfd",
            "sourceArchiveSha256" to "84ec38b7e7fb45a9f076e923e064e967e7c30b946b71b3b778444b05e8459c3c",
            "ndkRevision" to "28.2.13676358",
            "file" to "libpideck_prism_server.so",
            "patchSet" to "pideck-prism1",
            "patches" to prismPatches,
        )) { "Prism sidecar metadata is not exactly pinned" }
        prismPatches.forEach { metadata ->
            val patch = rootProject.file("third_party/prism/patches/${metadata.getValue("name")}")
            require(patch.isFile) { "Pinned Prism patch is missing: ${patch.name}" }
            val hash = MessageDigest.getInstance("SHA-256").digest(patch.readBytes())
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
            require(hash == metadata.getValue("sha256")) {
                "${patch.name} SHA-256 differs from native-runtime.json"
            }
        }
        val entries = root["files"] as? List<*> ?: error("native runtime files are missing")
        val expected = entries.associate { raw ->
            val item = raw as? Map<*, *> ?: error("native runtime entry must be an object")
            val name = item["name"] as? String ?: error("native runtime filename is missing")
            require(name.matches(Regex("lib[A-Za-z0-9._-]+\\.so"))) {
                "Unsafe native runtime filename: $name"
            }
            name to item
        }
        for ((fileKey, hashKey) in listOf("file" to "sha256", "optimizedFile" to "optimizedSha256")) {
            val fileName = tarkh.getValue(fileKey)
            require(expected[fileName]?.get("sha256") == tarkh.getValue(hashKey)) {
                "$fileName is missing or does not match the pinned Tarkh APK member"
            }
        }
        val actual = nativeDirectory.asFile.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".so") }
            ?.associateBy { it.name }
            ?: emptyMap()
        require(actual.keys == expected.keys) {
            "Bundled native files differ from native-runtime.json"
        }
        val digest = MessageDigest.getInstance("SHA-256")
        expected.forEach { (name, metadata) ->
            val file = actual.getValue(name)
            require(file.length() == (metadata["bytes"] as Number).toLong()) {
                "$name byte length differs from native-runtime.json"
            }
            digest.reset()
            val bytes = file.readBytes()
            val hash = digest.digest(bytes).joinToString("") {
                "%02x".format(it.toInt() and 0xff)
            }
            require(hash == metadata["sha256"]) {
                "$name SHA-256 differs from native-runtime.json"
            }
            // ZIP alignment alone does not make an ELF loadable on 16 KB Android devices.
            val elf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            require(bytes.size >= 64 && elf.getInt(0) == 0x464c457f
                    && elf.get(4).toInt() == 2 && elf.get(5).toInt() == 1
                    && elf.getShort(18).toInt() == 183) { "$name is not an arm64 ELF" }
            val table = elf.getLong(32)
            val entrySize = elf.getShort(54).toInt() and 0xffff
            val count = elf.getShort(56).toInt() and 0xffff
            require(table >= 64 && entrySize >= 56 && count > 0
                    && table <= bytes.size.toLong() - entrySize.toLong() * count) {
                "$name has invalid ELF program headers"
            }
            data class Segment(val type: Int, val address: Long, val size: Long)
            val segments = (0 until count).map { index ->
                val at = (table + index.toLong() * entrySize).toInt()
                val type = elf.getInt(at)
                val offset = elf.getLong(at + 8)
                val address = elf.getLong(at + 16)
                if (type == 1) {
                    val alignment = elf.getLong(at + 48)
                    require(alignment >= 16384 && alignment and (alignment - 1) == 0L
                            && offset % 16384 == address % 16384) {
                        "$name has a LOAD segment without 16 KB alignment; rebuild the native runtime"
                    }
                }
                Segment(type, address, elf.getLong(at + 40))
            }
            require(segments.any { it.type == 1 }) { "$name has no LOAD segments" }
            segments.filter { it.type == 0x6474e552 }.forEach { relro ->
                val end = relro.address + relro.size
                require(end % 16384 == 0L || segments.any {
                    it.type == 1 && it.address <= relro.address && it.address + it.size == end
                }) { "$name has a RELRO boundary that overlaps writable data on 16 KB pages" }
            }
        }
    }
}

tasks.register("verifyProductionSigning") {
    group = "verification"
    doLast {
        require(productionSigningAvailable) {
            "Production keystore environment is required; debug signing is forbidden"
        }
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20260719")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
}
