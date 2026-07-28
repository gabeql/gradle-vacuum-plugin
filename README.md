# gradle-vacuum-plugin

Runs the [vacuum](https://github.com/daveshanley/vacuum) OpenAPI linter as a real, cacheable Gradle
task. Plugin id `io.github.gabeql.vacuum`, task `vacuumLint`, wired into `check`.

A raw `Exec` task declares no inputs or outputs, so it re-runs on every build and can never be
cached, and `commandLine("vacuum", ...)` resolves against `PATH`: CI pins one version in a
Dockerfile, a developer has another from Homebrew, and the build passes in one place and fails in
the other. This plugin declares specs, ruleset, tool version and CLI flags as inputs and the report
as an output, so an unchanged lint is `UP-TO-DATE` and a clean checkout is `FROM-CACHE`. It
downloads the pinned release binary for the host OS/arch and **never** falls back to a
system-installed one: if it cannot be acquired the build fails with an actionable message.

## Install

Not on the Gradle Plugin Portal yet; portal publication is pending. Resolve from GitHub Packages:

```kotlin
// settings.gradle.kts
pluginManagement {
    repositories {
        maven {
            url = uri("https://maven.pkg.github.com/gabeql/gradle-vacuum-plugin")
            credentials {  // GitHub Packages requires auth even for public artifacts
                username = System.getenv("GITHUB_ACTOR")
                password = System.getenv("GITHUB_TOKEN")
            }
        }
        gradlePluginPortal()
    }
    plugins { id("io.github.gabeql.vacuum") version "0.1.0" }
}
```

Or from a checkout, no credentials needed: `pluginManagement { includeBuild("../gradle-vacuum-plugin") }`.

## Usage

Nothing needs installing beforehand — vacuum is a single static Go binary.

```kotlin
plugins { id("io.github.gabeql.vacuum") }
vacuum {
    // Required: documents to lint. Directories are expanded.
    inputSpecs.from(layout.projectDirectory.file("api/openapi.yaml"))
    // Optional: vacuum accepts its own rulesets and Spectral ones.
    ruleset.set(layout.projectDirectory.file("vacuum-ruleset.yaml"))
    toolVersion.set("0.30.0")   // pinned CLI version
    failOnError.set(true)       // fail the build on findings (default)
    failSeverity.set("error")   // error | warn | info | hint
    minimumScore.set(80)        // fail below this quality score (0-100)
    additionalArguments.set(listOf("--hard-mode"))
}
```

The report lands in `build/reports/vacuum/report.txt`. Pointing `inputSpecs` at paths that match
nothing is a build failure, not a silent skip.

## Caching and pinning

The binary downloads once per machine into `~/.gradle/vacuum-cli/` and survives `clean`. An
in-process lock plus a file lock guard acquisition, and installs land atomically via a staging
directory. The tarball is parsed by a reader that honours GNU long-name headers and rejects
truncated name fields — the extracted file is chmod +x'd and run, so matching a truncated path
would be arbitrary code execution.

Only name and version are fingerprinted as inputs. Host platform, `downloadUrlTemplate` (taking
`{version}`/`{os}`/`{arch}`, so it can point at a mirror) and `sha256` are `@Internal`, so mirrors
and OS differences do not partition the cache. `sha256` upgrades the pin to exact bytes, enforced at
download time; adding one after a cold resolve re-verifies rather than reusing unchecked bytes.
`--offline` succeeds when the cache is warm.

## Building

`./gradlew build` runs unit and TestKit tests; `-Pvacuum.allowNetwork=false` skips network ones.

## License

MIT.
