# Third-Party Notices

`hogo-panel` is licensed under the [MIT License](LICENSE).
Muse direct integration code and protocol conformance test vectors in `app/src/main/kotlin/io/github/ysogabe/hogo/panel/muse/` and `app/src/test/resources/vectors/` incorporate or derive from the third-party components listed below.

Full text of the Apache License 2.0 is included at [LICENSES/Apache-2.0.txt](LICENSES/Apache-2.0.txt).

---

## 1. `echo-muse` (MIT License)

- **Source**: <https://github.com/nuitsjp/echo-muse> (commit `a3bbd45`)
- **Used in**: `app/src/main/kotlin/io/github/ysogabe/hogo/panel/muse/` (protocol and BLE pairing server port, adapted for `hogo-panel`) and conformance tests under `app/src/test/kotlin/io/github/ysogabe/hogo/panel/muse/`
- **License**: MIT License

```text
Copyright (c) 2026 Atsushi Nakamura

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```

---

## 2. Meta `muse-gadget-sdk` (Apache License 2.0)

- **Source**: <https://github.com/facebookincubator/muse-gadget-sdk> (protocol test vectors copied verbatim via `echo-muse` commit `a3bbd45`; upstream commit SHA was not recorded in `echo-muse`)
- **Used in**:
  - `app/src/test/resources/vectors/link_pairing_v5.json` and `app/src/test/resources/vectors/vm-select-v1.json` (protocol conformance test vectors)
  - Protocol interoperability design ported via `echo-muse`
- **License**: Apache License 2.0 (full text: [LICENSES/Apache-2.0.txt](LICENSES/Apache-2.0.txt))

```text
Copyright (c) Meta Platforms, Inc. and affiliates.

Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

    http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
```

---

## 3. Gradle Runtime Dependencies (Pinned Versions)

Native binaries (`.so`), `libopus`, `ExecuTorch`, `esp-nn`, and `esp-micro-speech-features` are **not** included in `hogo-panel`.

### Direct Runtime Dependencies

- **OkHttp** (`com.squareup.okhttp3:okhttp:4.12.0`) — Apache License 2.0 ([LICENSES/Apache-2.0.txt](LICENSES/Apache-2.0.txt))
- **Bouncy Castle Provider** (`org.bouncycastle:bcprov-jdk18on:1.80.2`) — Bouncy Castle Licence (MIT-style, <https://www.bouncycastle.org/licence.html>)
  - Used as an explicit provider instance only (not globally registered via `Security.insertProviderAt`).

```text
Copyright (c) 2000-2024 The Legion of the Bouncy Castle Inc. (https://www.bouncycastle.org)

Permission is hereby granted, free of charge, to any person obtaining a copy of this software and
associated documentation files (the "Software"), to deal in the Software without restriction,
including without limitation the rights to use, copy, modify, merge, publish, distribute, sublicense,
and/or sell copies of the Software, and to permit persons to whom the Software is furnished to do so,
subject to the following conditions:

The above copyright notice and this permission notice shall be included in all copies or substantial
portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED,
INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR
PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE
LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR
OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER
DEALINGS IN THE SOFTWARE.
```

- **Kotlin Coroutines** (`org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0`, `org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0`) — Apache License 2.0 ([LICENSES/Apache-2.0.txt](LICENSES/Apache-2.0.txt))

### Resolved Transitive Runtime Dependencies (`releaseRuntimeClasspath`)

Measured via `./gradlew :app:dependencies --configuration releaseRuntimeClasspath`:

- `com.squareup.okio:okio:3.6.0` / `com.squareup.okio:okio-jvm:3.6.0` — Apache License 2.0
- `org.jetbrains.kotlin:kotlin-stdlib:2.1.0` — Apache License 2.0
- `org.jetbrains.kotlin:kotlin-stdlib-common:2.1.0` (constraint) — Apache License 2.0
- `org.jetbrains.kotlin:kotlin-stdlib-jdk7:1.9.10` — Apache License 2.0
- `org.jetbrains.kotlin:kotlin-stdlib-jdk8:1.9.10` — Apache License 2.0
- `org.jetbrains.kotlinx:kotlinx-coroutines-bom:1.9.0` — Apache License 2.0
- `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm:1.9.0` — Apache License 2.0
- `org.jetbrains:annotations:23.0.0` — Apache License 2.0

### Test-only Dependencies

- **JUnit** (`junit:junit:4.13.2`) — Eclipse Public License 1.0
- **OkHttp MockWebServer** (`com.squareup.okhttp3:mockwebserver:4.12.0`) — Apache License 2.0
- **Kotlin Coroutines Test** (`org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0`) — Apache License 2.0
- **JSON-java** (`org.json:json:20240303`) — Public Domain / JSON License

Checksums for all dependencies (including Lint and Release artifacts) are verified by `gradle/verification-metadata.xml` (SHA-256). Note that `verify-signatures="false"`, so hashes reflect trust-on-first-use from the configured repositories.

### Dependency Update Procedure

1. Update pinned version numbers explicitly in `app/build.gradle.kts` (do not use dynamic ranges).
2. Review published security advisories for OkHttp, Bouncy Castle, and Kotlin Coroutines before bumping.
3. Regenerate `gradle/verification-metadata.xml` covering debug, release, unit test, and lint artifacts:
   `./gradlew --write-verification-metadata sha256 testDebugUnitTest assembleDebug lintDebug assembleRelease`
4. Refresh the resolved transitive dependency list above with `./gradlew :app:dependencies --configuration releaseRuntimeClasspath`, and run the full test and protocol conformance suite.
