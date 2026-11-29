# MyDebug Config Management

An IntelliJ IDEA plugin (and a small command-line tool) that assembles the configuration folder an application
reads when you run it locally.

Pick an **environment** and an **instance** from a config repository, and the plugin collects the matching files,
fills `{{KEY}}` placeholders from a PAM vault, applies your local overrides and writes the result to a target folder.
The source repository is only ever read; the write target cannot be inside it.

[Türkçe](README.tr.md)

[▶ Watch the walkthrough (1:59)](https://mustafaergan.github.io/configmanagement/)

![Every setting with its source](docs/screenshots/1-resolved.png)

## Other editors

The same tool is also available for **VS Code**
([Marketplace](https://marketplace.visualstudio.com/items?itemName=optona.mydebug-config-management), [`vscode/`](vscode/README.md),
TypeScript, no Java needed) and
**Eclipse** (`eclipse/`, built with Tycho, embeds the `core` library;
[Eclipse Marketplace](https://marketplace.eclipse.org/content/mydebug-config-management) or the update site
`https://mustafaergan.github.io/configmanagement/eclipse/`, needs Java 21). Build them with:

    cd vscode && npm install && npm run compile && npm test && npm run package
    ./gradlew :core:jar && cd eclipse && mvn clean verify   # update site under eclipse/*.site/target

## Repository layout it expects

    <root>/<environment>/<common>/*      shared files
    <root>/<environment>/<instance>/*    instance-specific files (wins when the same name exists in both)

The output is flat: `<application folder>/<config sub-path>/<file>`.
Nothing is hard-coded: root folder, excluded folders, target path and the JVM property name all come from settings.

## Features

- **One vault request** — every distinct placeholder is resolved from a single GET, cached for a configurable time.
- **Manual values** — no vault at hand? Choose *Manual JSON* and paste a JSON object such as
  `{"DB_PASSWORD": "secret"}`; placeholders are filled from it instead. The JSON is kept in the IDE password store,
  not in a settings file. On the command line use `--values <file.json>`.
- **Protected files** — a protected file is never opened and never written, so hand-edited local files survive.
- **Overrides** — key-level overrides from a table or a `KEY=VALUE` file; unknown keys produce a warning instead of
  being added silently.
- **Preview first** — nothing is written until you confirm; double-click a row for a diff against the current file.
- **Byte-exact output** — only the matched `{{...}}` range and overridden values change. CRLF/LF, indentation and
  trailing whitespace are preserved, no BOM is added, XML files are never parsed. Files are written to a temporary
  file, moved into place and read back to verify.
- **Missing keys stay visible** — a key that is absent (or empty) in the vault is left as a placeholder, never
  written as an empty value.
- **Run configurations** — add `--config dev` or `--config dev:dev02` to the program arguments (optional
  `--no-pam`, `--refresh`). The config is written, `-D<property>=<application folder>` is added and the arguments
  are removed before they reach the application.
- **Branches** — *Refresh / Branch…* fetches, lets you pick a branch from a searchable list, pulls it
  (fast-forward only) and shows which settings changed. Pick the current branch to just pull the latest commits.

Precedence: protected file (never opened) → repository value → vault → override table → overrides file.

## Usage

1. *Settings | Tools | MyDebug Config Management*: vault URL (token included, one piece), data field name, timeouts,
   cache. *Test Connection* lists the key names it received.
2. *Settings | Tools | MyDebug Config Management | Repository and Target*: root folder (or a Git URL and a clone
   location), excluded folders, application folder, config sub-path, JVM property name, protected files, overrides.
3. *MyDebug Config* tool window: choose environment and instance, then *Resolve and Write*.

## Modules

| Module | Contents |
|---|---|
| `core` | IDE-independent library and CLI: discovery, placeholder substitution, protection, overrides, vault client, backup, verification, git. |
| `plugin` | IntelliJ layer: settings, tool window, preview, run-configuration extension, branch switching. |

## Build

    ./gradlew :core:test            # core tests
    ./gradlew :plugin:buildPlugin   # plugin/build/distributions/configmanagement-<version>.zip
    ./gradlew :plugin:verifyPlugin  # Plugin Verifier against the oldest supported and the local IDE
    ./gradlew :core:installDist     # core/build/install/mydebug-config/bin/mydebug-config

The plugin is built against the IDE at `platformLocalPath` in `gradle.properties` (or downloads `platformVersion`).
Requires JDK 21 to build. Compatible with IntelliJ IDEA 2025.1 and later.

Install: *Settings | Plugins | ⚙ | Install Plugin from Disk…* and select the zip.

## Command line

    mydebug-config --root <root> --list
    mydebug-config --root <root> --env dev --instance dev01 --appdir <folder> --subpath app/conf --no-pam --dry-run

Run `mydebug-config --root <root> --help` for all options.

## Screenshots

![Preview before anything is written](docs/screenshots/2-preview.png)

![Diff against the current target file](docs/screenshots/3-file-diff.png)

![Settings that changed between two branches](docs/screenshots/4-branch-settings-diff.png)

![Repository, target, protected files and overrides](docs/screenshots/5-settings.png)

![Manual JSON values instead of the vault](docs/screenshots/6-manual-json.png)

![Settings changed by pulling the current branch](docs/screenshots/7-pull-settings-diff.png)

## License

Apache-2.0
