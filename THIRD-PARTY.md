# The work of others

What is **in the app**, with the full text of each licence, is in [walkie/src/main/assets/licences.txt](walkie/src/main/assets/licences.txt), which can also be read in the app under Settings, About Beeswax. The versions are in [gradle/libs.versions.toml](gradle/libs.versions.toml).

What is only used to **build and test** it, and is not in the app:

| What | Version | Licence |
|---|---|---|
| Gradle | 8.13 | Apache-2.0 |
| The Gradle wrapper in `gradle/wrapper/` | 9.9.4 | Apache-2.0 |
| Android Gradle plugin | 8.13.2 | Apache-2.0 |
| R8, which comes with it | | BSD-3-Clause |
| Kotlin plugin for Gradle and compiler | 2.0.21 | Apache-2.0 |
| JUnit | 4.13.2 | EPL-1.0 |
| Truth | 1.4.4 | Apache-2.0 |
| kotlinx-coroutines-test | 1.8.1 | Apache-2.0 |
| org.json (JSON-java) | 20240303 | Public domain |

The wrapper's `gradle-wrapper.jar` is the only one of these in this repository. The rest comes from Maven Central, Google's Maven repository and the Gradle Plugin Portal.
