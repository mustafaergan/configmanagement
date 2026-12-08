# Changelog

## 0.2.1

- Fixed: the first key of a file starting with a UTF-8 BOM was not recognised.
- CLI: unknown arguments and options without a value are rejected.

## 0.2.0

- First VS Code release, matching version 0.2.0 of the IntelliJ IDEA plugin: environment / instance selection,
  `{{KEY}}` placeholders from a PAM vault or manual values, protected files, overrides, preview with diff,
  byte-exact output with backup, branch switching with fast-forward pull and settings diff, Java launch integration.
- The vault URL and the manual values are kept in the VS Code secret storage.
