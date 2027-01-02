# manatan-kit Maven Repository (`mvn-repo`)

This branch hosts the published Maven artifacts for **`com.manatan.kit:manatan-core`** so Android projects can resolve it directly via Gradle or Apache Maven without Maven Central, JitPack, or a GitHub Packages token.

Artifacts are automatically published here by [`.github/workflows/publish.yml`](https://github.com/verizonkert/manatan-kit/blob/main/.github/workflows/publish.yml) with `keep_files: true`, preserving previous versions alongside new releases.

## Usage

### Gradle (Kotlin DSL)

Add the repository to `settings.gradle.kts` (or `build.gradle.kts`):
```kotlin
dependencyResolutionManagement {
    repositories {
        maven { url = uri("https://raw.githubusercontent.com/verizonkert/manatan-kit/mvn-repo/") }
    }
}
```

Add the dependency:
```kotlin
dependencies {
    implementation("com.manatan.kit:manatan-core:0.2.0")
}
```

### Apache Maven (`pom.xml`)

```xml
<repositories>
    <repository>
        <id>manatan-kit-mvn-repo</id>
        <url>https://raw.githubusercontent.com/verizonkert/manatan-kit/mvn-repo/</url>
    </repository>
</repositories>

<dependencies>
    <dependency>
        <groupId>com.manatan.kit</groupId>
        <artifactId>manatan-core</artifactId>
        <version>0.2.0</version>
    </dependency>
</dependencies>
```

## Contents

- `com/manatan/kit/manatan-core/<version>/` — `.aar`, `-sources.jar`, `.pom`, `.module`, and checksums (`.md5`, `.sha1`, `.sha256`, `.sha512`)
- `com/manatan/kit/manatan-core/maven-metadata.xml` — Published version metadata

For source code and full documentation, see the [`main`](https://github.com/verizonkert/manatan-kit/tree/main) branch and [Wiki](https://github.com/verizonkert/manatan-kit/wiki).
