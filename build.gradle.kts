plugins {
	kotlin("jvm") version "2.3.21"
	kotlin("plugin.spring") version "2.3.21"
	id("org.springframework.boot") version "4.1.2"
	id("io.spring.dependency-management") version "1.1.7"
}

group = "dev.havlicek"
version = "0.0.1-SNAPSHOT"

java {
	toolchain {
		languageVersion = JavaLanguageVersion.of(21)
	}
}

// DevSpend is a second main (the devSpend task). The application entry stays the Boot one.
springBoot {
	mainClass.set("dev.havlicek.studyguide.StudyGuideApplicationKt")
}

repositories {
	mavenCentral()
}

extra["springAiVersion"] = "2.1.0"

// Live evals (./gradlew evalStudy) are a separate source set. `build` compiles them only because
// the unit tests depend on them. The JavaExec task is not wired into build, check, or test.
val evalSourceSet = sourceSets.create("eval")
evalSourceSet.compileClasspath += sourceSets.main.get().output + sourceSets.main.get().compileClasspath
evalSourceSet.runtimeClasspath += sourceSets.main.get().output + sourceSets.main.get().runtimeClasspath

dependencies {
	implementation("org.springframework.boot:spring-boot-starter-webmvc")
	implementation("org.springframework.boot:spring-boot-starter-validation")
	implementation("org.springframework.boot:spring-boot-starter-security")
	implementation("org.springframework.boot:spring-boot-starter-oauth2-resource-server")
	implementation("org.springframework.boot:spring-boot-starter-actuator")
	implementation("io.micrometer:micrometer-registry-prometheus")
	// Boot 4.1 line (3.2.x is built on Spring Boot 4.1.2). Swagger UI stays off unless OPENAPI_UI_ENABLED=true.
	implementation("org.springdoc:springdoc-openapi-starter-webmvc-ui:3.2.0")
	implementation("org.springframework.boot:spring-boot-starter-jdbc")
	implementation("org.springframework.boot:spring-boot-starter-flyway")
	implementation("org.flywaydb:flyway-database-postgresql")
	implementation("org.jetbrains.kotlin:kotlin-reflect")
	implementation("tools.jackson.module:jackson-module-kotlin")
	// Phase 4: PDF text layer. Images are normalized with the JDK ImageIO plus metadata-extractor for EXIF orientation.
	implementation("org.apache.pdfbox:pdfbox:3.0.7")
	implementation("com.drewnoakes:metadata-extractor:2.19.0")
	// OpenAI via Spring AI 2.1 (built on the official openai-java SDK); spring.ai.openai.chat.api=responses
	implementation("org.springframework.ai:spring-ai-starter-model-openai")
	runtimeOnly("org.postgresql:postgresql")
	// starts compose.yaml (pgvector/pgvector:pg17) on bootRun; disable with SPRING_DOCKER_COMPOSE_ENABLED=false
	developmentOnly("org.springframework.boot:spring-boot-docker-compose")
	testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
	testImplementation("org.springframework.boot:spring-boot-starter-security-test")
	testImplementation("org.jetbrains.kotlin:kotlin-test-junit5")
	testRuntimeOnly("org.junit.platform:junit-platform-launcher")
	// Jackson 3 YAML, same tools.jackson line as the app. Only the eval source set parses case.yaml.
	add("evalImplementation", "tools.jackson.dataformat:jackson-dataformat-yaml")
}

// Eval unit tests run with `build`. They need the eval classes and the YAML parser.
sourceSets.named("test") {
	compileClasspath += evalSourceSet.output
	runtimeClasspath += evalSourceSet.output + evalSourceSet.runtimeClasspath
}

dependencyManagement {
	imports {
		mavenBom("org.springframework.ai:spring-ai-bom:${property("springAiVersion")}")
	}
}

kotlin {
	compilerOptions {
		freeCompilerArgs.addAll("-Xjsr305=strict", "-Xannotation-default-target=param-property")
	}
}

// Tests talk to a real Postgres (local DB ai_study_guide_test, CI: pgvector/pgvector:pg17 service container).
// Live tests (JUnit tag "live") call OpenAI and cost money: never part of `build`/`test`, only `liveTest`.
tasks.test {
	useJUnitPlatform { excludeTags("live") }
}

val liveTest by tasks.registering(Test::class) {
	group = "verification"
	description = "Runs @Tag(\"live\") tests against OpenAI (needs OPENAI_API_KEY; costs a few cents)"
	testClassesDirs = sourceSets.test.get().output.classesDirs
	classpath = sourceSets.test.get().runtimeClasspath
	useJUnitPlatform { includeTags("live") }
	outputs.upToDateWhen { false }
	testLogging { events("passed", "skipped", "failed"); showStandardStreams = true }
	val hasKey = providers.environmentVariable("OPENAI_API_KEY").map { it.isNotBlank() }.orElse(false)
	val skip = providers.gradleProperty("skipLive").isPresent
	onlyIf("OPENAI_API_KEY is set and -PskipLive is absent") { hasKey.get() && !skip }
}

// Secret scan: gitleaks over the working tree, wired into `check` (and so `build`). Skipped with a warning when
// gitleaks isn't installed, so a fresh clone still builds; CI runs gitleaks in its own workflow (gitleaks.yml).
val secretScan by tasks.registering(Exec::class) {
	group = "verification"
	description = "Scans the working tree for secrets with gitleaks (skipped if gitleaks is not installed)"
	val gitleaks = providers.environmentVariable("PATH").map { path ->
		path.split(File.pathSeparator).map { File(it, "gitleaks") }.firstOrNull { it.canExecute() }?.absolutePath ?: ""
	}
	val root = layout.projectDirectory.asFile
	onlyIf("gitleaks is installed") {
		gitleaks.get().isNotEmpty().also { found ->
			if (!found) logger.warn("WARNING: gitleaks not found on PATH, secretScan skipped (install: https://github.com/gitleaks/gitleaks#installing)")
		}
	}
	workingDir = root
	executable = "gitleaks"
	args("dir", ".", "--config", ".gitleaks.toml", "--redact", "--no-banner", "--exit-code", "1")
}

tasks.check { dependsOn(secretScan) }

// Live eval run. Not a dependency of build, check, or test. Fails with a clear message when the
// operator has not set OPENAI_API_KEY and EVAL_SAMPLES_DIR. The unit tests do not need either.
val evalStudy by tasks.registering(JavaExec::class) {
	group = "verification"
	description = "Runs the study eval harness (OPENAI_API_KEY and EVAL_SAMPLES_DIR; not part of build)"
	classpath = evalSourceSet.runtimeClasspath
	mainClass.set("dev.havlicek.studyguide.eval.EvalStudyKt")
	workingDir = layout.projectDirectory.asFile
	dependsOn("evalClasses")
	outputs.upToDateWhen { false }
	doFirst {
		val key = System.getenv("OPENAI_API_KEY").orEmpty()
		val samples = System.getenv("EVAL_SAMPLES_DIR").orEmpty()
		if (key.isBlank() || samples.isBlank()) {
			throw GradleException(
				"evalStudy needs OPENAI_API_KEY and EVAL_SAMPLES_DIR. " +
					"Example: EVAL_SAMPLES_DIR=/path/to/samples EVAL_MAX_USD=0.10 ./gradlew evalStudy",
			)
		}
	}
}

// Rewrites docs/openapi.json from the live spec. Not part of build. The contract test fails when the file is stale.
val generateOpenApi by tasks.registering(Test::class) {
	group = "documentation"
	description = "Rewrites docs/openapi.json (needs Postgres; not part of build)"
	testClassesDirs = sourceSets.test.get().output.classesDirs
	classpath = sourceSets.test.get().runtimeClasspath
	useJUnitPlatform { includeTags("openapi") }
	systemProperty("updateOpenApi", "true")
	outputs.upToDateWhen { false }
}

// Prints DEV+EVAL spend vs the budget. Needs DB_URL / DB_USERNAME / DB_PASSWORD; ceilings default to $10 / refuse at $8.
val devSpend by tasks.registering(JavaExec::class) {
	group = "application"
	description = "Prints total DEV+EVAL LLM spend versus the budget (DB_URL, DB_USERNAME, DB_PASSWORD)"
	classpath = sourceSets.main.get().runtimeClasspath
	mainClass.set("dev.havlicek.studyguide.usage.DevSpend")
	dependsOn(tasks.classes)
}
