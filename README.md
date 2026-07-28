# gradle-vacuum-plugin

Runs the [vacuum](https://github.com/daveshanley/vacuum) OpenAPI linter from Gradle.
Plugin id `io.github.gabeql.vacuum`, task `vacuumLint`, wired into `check`.

Inputs and outputs are declared, so an unchanged lint is `UP-TO-DATE` and a clean checkout is
`FROM-CACHE`. The pinned release binary downloads for the host OS/arch, so builds don't depend on
whatever `vacuum` is on `PATH`.

## Install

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

Or from a checkout: `pluginManagement { includeBuild("../gradle-vacuum-plugin") }`.

## Usage

```kotlin
plugins { id("io.github.gabeql.vacuum") }
vacuum {
    // Required: documents to lint. Directories are expanded.
    inputSpecs.from(layout.projectDirectory.file("api/openapi.yaml"))
    // Optional: vacuum accepts its own rulesets and Spectral ones.
    ruleset.set(layout.projectDirectory.file("vacuum-ruleset.yaml"))
    toolVersion.set("0.30.0")
    failOnError.set(true)       // default
    failSeverity.set("error")   // error | warn | info | hint
    minimumScore.set(80)        // fail below this quality score (0-100)
    additionalArguments.set(listOf("--hard-mode"))
}
```

The report lands in `build/reports/vacuum/report.txt`.

## Notes

- The binary downloads once per machine into `~/.gradle/vacuum-cli/` and survives `clean`.
- Only name and version are fingerprinted, so mirrors and OS differences don't partition the cache.
- `downloadUrlTemplate` takes `{version}`/`{os}`/`{arch}` and can point at a mirror. `sha256` pins
  exact bytes.
- `inputSpecs` matching nothing fails the build rather than skipping.
- `./gradlew build` runs the tests; `-Pvacuum.allowNetwork=false` skips the network ones.

## License

MIT.
