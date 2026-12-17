# Real sample packages

Place genuine Windows Phone packages (`.xap`, `.appx`, `.appxbundle`) in this directory to run the inspector over them.

```bash
./gradlew :core:package-manager:test --tests '*ZipArchiveReaderTest*'
```

The test `real packages dropped into the sample folder are inspected` is skipped while this directory holds no package and prints a report for every package otherwise. A different directory can be used by passing `-Dlumiax.sampleDir=/path/to/packages` as a Gradle test system property.

Notes:

- This directory is ignored by git. Do not commit application packages: they are the property of their publishers.
- Packages downloaded from the Windows Phone Store are encrypted and are reported as unreadable. Use decrypted or developer-built packages.
- On the JVM the PE scanner is not available, so the architecture is derived from the manifest only. Use the LumiaX app for full binary analysis.
